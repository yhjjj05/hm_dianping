package com.hmdp.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.common.Result;
import com.hmdp.common.UserHolder;
import com.hmdp.common.constant.RedisConstants;
import com.hmdp.common.constant.SystemConstants;
import com.hmdp.mapper.BlogCommentsMapper;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.pojo.dto.BlogCommentDTO;
import com.hmdp.pojo.dto.UserDTO;
import com.hmdp.pojo.entity.Blog;
import com.hmdp.pojo.entity.BlogComments;
import com.hmdp.pojo.entity.User;
import com.hmdp.pojo.result.PageResult;
import com.hmdp.service.IBlogCommentsService;
import com.hmdp.service.IUserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class BlogCommentsServiceImpl extends ServiceImpl<BlogCommentsMapper, BlogComments> implements IBlogCommentsService {


    // 评论功能：
    // 1. 发表评论：校验笔记存在；传了 answerId 就查被回复的评论，
    //    校验同笔记、未隐藏，归一出楼根 parent_id → 写入 tb_blog_comments，
    //    同时落 reply_user_id（= 被回复评论的作者，一级评论为 0），
    //    同一事务内把 tb_blog.comments 原子 +1
    // 2. 笔记评论列表：只分页查一级评论（作者看全部、别人只看 status=0），
    //    批量补评论人昵称/头像、每楼回复数 replyCount、当前用户的点赞状态
    // 3. 楼中楼：按楼根分页查回复，时间正序；同样按作者过滤隐藏，
    //    补评论人、被回复人昵称（目标已删显示"该评论已删除"）、点赞状态
    // 4. 收到的消息：两路 OR —— 我笔记下别人发的评论（blog_id IN）+
    //    别人对我评论的回复（reply_user_id = 我）；过滤自己发的和隐藏的，
    //    批量补评论人、来源笔记标题（按本页实际 blogId 查）和 replyToMe 标记
    // 5. 删除评论：只能删自己的；一级评论整楼删除（连同所有回复），
    //    按实际删除且"可见"的条数扣 tb_blog.comments，
    //    提交后（afterCommit）逐条删点赞集合
    // 6. 隐藏/恢复：只有笔记作者可操作，改 status 并同步 tb_blog.comments ±1
    // 7. 未读红点：收到集合中 id 大于我的已读水位（tb_user.notify_read_id）的条数；
    //    进入消息页把水位抬到当前最大评论 id（整页已读），不再按条记 is_read
    //
    // 数据结构（楼中楼，只做两级）：
    // 一级评论 parent_id = 0、answer_id = 0、reply_user_id = 0；
    // 回复 parent_id = 楼根 id、answer_id = 被回复的那条、reply_user_id = 那条的作者；
    // 回复的回复也挂同一楼根下，用 answer_id 区分"回复谁"；
    // 已读状态按接收者记在 tb_user.notify_read_id 上（评论 id 全局自增，天然当水位）
    //
    // 点赞流程：
    // 1. 取当前用户，拼出 key 和 member
    // 2. ZADD 尝试加入：真正新增返回 true，已存在返回 false（并刷新 score）
    // 3. true → 点赞：DB liked +1
    //    - DB 失败：ZREM 回滚刚加入的成员，返回失败
    // 4. false → 已点赞，走取消：Lua 原子执行 ZREM，集合为空时顺带 DEL key，
    //    返回真正删掉的人数
    // 5. 删到了人 → DB liked -1
    //    - gt("liked", 0) 防止 UNSIGNED 列被减成负数
    //    - DB 失败：ZADD 把成员加回，返回失败
    // 6. DB 更新失败统一走 rollbackRedis：Redis 回滚幂等、可有限重试，最终失败记日志


    /**
     * 直接注入 BlogMapper，BlogServiceImpl 已经依赖 IBlogCommentsService（删除笔记时级联删评论），
     * 再反向依赖会形成循环依赖，用 Mapper 只做「查笔记 + 改计数」两件事，最省事
     */
    private final BlogMapper blogMapper;

    private final IUserService userService;

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * Redis 回滚重试次数：ZADD / ZREM 幂等，失败可安全重试
     */
    private static final int REDIS_ROLLBACK_RETRY_TIMES = 3;

    /**
     * 评论人已被注销时的展示信息
     */
    private static final String DEFAULT_AUTHOR_NAME = "用户已注销";
    private static final String DEFAULT_AUTHOR_ICON = "/imgs/icons/default-icon.png";


    /**
     * 取消点赞：ZREM 后集合为空则删除 key，避免空 ZSet 永久残留
     * ZCARD 返回集合当前成员数；key 不存在时返回 0
     * KEYS[1]：comment:liked:{commentId}；
     * ARGV[1]：userId
     */
    private static final DefaultRedisScript<Long> UNLIKE_SCRIPT = new DefaultRedisScript<>(
            "local removed = redis.call('zrem', KEYS[1], ARGV[1]); " +
                    "if redis.call('zcard', KEYS[1]) == 0 then " +
                    "redis.call('del', KEYS[1]); " +
                    "end; " +
                    "return removed",
            Long.class);


    /**
     * 发表评论
     */
    @Override
    @Transactional
    public Result saveComment(BlogCommentDTO dto) {
        // 1. 笔记必须存在
        Blog blog = blogMapper.selectById(dto.getBlogId());
        if (blog == null) {
            return Result.fail("笔记不存在");
        }

        Long userId = UserHolder.getUser().getId();

        // 2. 组装评论：一级评论 parent_id=0、answer_id=0；
        // 回复由前端传 answerId（被回复的那条），楼根 parent_id 由后端推导
        Long parentId = 0L;
        Long answerId = 0L;

        // 被回复评论的作者，一级评论为 0；消息查询靠它把回复推给被回复人
        Long replyUserId = 0L;

        if (dto.getAnswerId() != null) {
            BlogComments target = getById(dto.getAnswerId());

            if (target == null) {
                return Result.fail("该评论不存在");
            }

            if (!target.getBlogId().equals(dto.getBlogId())) {
                return Result.fail("该评论不属于这篇笔记");
            }

            if (Boolean.TRUE.equals(target.getStatus())) {
                return Result.fail("该评论已被隐藏");
            }

            parentId = target.getParentId() == 0 ? target.getId() : target.getParentId();
            answerId = target.getId();
            replyUserId = target.getUserId();
        }

        BlogComments comment = new BlogComments()
                .setUserId(userId)
                .setBlogId(dto.getBlogId())
                .setParentId(parentId)
                .setAnswerId(answerId)
                .setReplyUserId(replyUserId)
                .setContent(dto.getContent().trim())
                .setLiked(0)
                .setStatus(false);

        if (!save(comment)) {
            return Result.fail("评论失败，请稍后重试");
        }

        // 3. 原子自增评论数；coalesce 兼容历史数据里为 NULL 的 comments
        int updated = blogMapper.update(null, new UpdateWrapper<Blog>()
                .eq("id", dto.getBlogId())
                .setSql("comments = coalesce(comments, 0) + 1"));

        if (updated == 0) {
            // 校验之后笔记被并发删除：抛异常让已插入的评论一起回滚
            throw new IllegalStateException("笔记已被删除");
        }

        return Result.ok(comment.getId());
    }


    /**
     * 分页查询某条笔记的评论
     */
    @Override
    public Result queryCommentsByBlog(Long blogId, Integer current) {
        if (blogId == null) {
            return Result.fail("笔记 id 不能为空");
        }

        // 笔记作者能看到自己隐藏的评论，方便恢复；其他人只看正常评论
        Blog blog = blogMapper.selectById(blogId);
        boolean isAuthor = isBlogAuthor(blog);

        Page<BlogComments> page = query()
                .eq("blog_id", blogId)
                .eq("parent_id", 0)          // 只查一级评论，回复不进主列表
                .eq(!isAuthor, "status", 0)
                .orderByDesc("create_time")
                .orderByDesc("id")
                .page(new Page<>(normalizeCurrent(current), SystemConstants.MAX_PAGE_SIZE));

        List<BlogComments> records = page.getRecords();

        fillCommentUserBatch(records, null);
        fillCommentLikedBatch(records);
        fillCommentReplyCountBatch(records, isAuthor);

        return Result.ok(new PageResult<>(records, page.getCurrent() < page.getPages()));
    }

    /**
     * 批量填充这一页一级评论的回复数 replyCount
     */
    private void fillCommentReplyCountBatch(List<BlogComments> comments, boolean isAuthor) {
        if (comments.isEmpty()) {
            return;
        }

        List<Long> commentIds = comments.stream()
                .map(BlogComments::getId)
                .collect(Collectors.toList());

        QueryWrapper<BlogComments> wrapper = new QueryWrapper<>();
        wrapper.select("parent_id", "count(*) as cnt")
                .in("parent_id", commentIds)
                .eq(!isAuthor, "status", 0)
                .groupBy("parent_id");

        List<Map<String, Object>> rows = baseMapper.selectMaps(wrapper);

        // parent_id -> 回复数
        Map<Long, Integer> countMap = new HashMap<>();
        for (Map<String, Object> row : rows) {
            Long parentId = ((Number) row.get("parent_id")).longValue();
            Integer cnt = ((Number) row.get("cnt")).intValue();

            countMap.put(parentId, cnt);
        }

        comments.forEach(c -> c.setReplyCount(countMap.getOrDefault(c.getId(), 0)));
    }


    /**
     * 分页查询某条一级评论下的回复（楼中楼，时间正序）
     */
    @Override
    public Result queryReplies(Long parentId, Integer current) {
        if (parentId == null || parentId <= 0) {
            return Result.fail("评论 id 无效");
        }

        // 1. 查楼根评论并校验
        BlogComments parent = getById(parentId);

        if (parent == null) {
            return Result.fail("评论不存在");
        }

        if (parent.getParentId() != 0) {
            return Result.fail("只能查看一级评论的回复");
        }

        // 判断笔记作者
        Blog blog = blogMapper.selectById(parent.getBlogId());
        boolean isAuthor = isBlogAuthor(blog);

        if (Boolean.TRUE.equals(parent.getStatus()) && !isAuthor) {
            return Result.fail("评论不存在");
        }

        // 2. 分页查这楼的回复
        Page<BlogComments> page = query()
                .eq("parent_id", parentId)
                .eq(!isAuthor, "status", 0)
                .orderByAsc("create_time")
                .orderByAsc("id")
                .page(new Page<>(normalizeCurrent(current), SystemConstants.MAX_PAGE_SIZE));

        // 3. 批量填充
        List<BlogComments> records = page.getRecords();

        fillCommentUserBatch(records, null);
        fillCommentLikedBatch(records);
        fillCommentReplyNameBatch(records);

        return Result.ok(new PageResult<>(records, page.getCurrent() < page.getPages()));
    }

    /**
     * 批量填充被回复人的昵称 replyToNickName
     */
    private void fillCommentReplyNameBatch(List<BlogComments> comments) {
        if (comments.isEmpty()) {
            return;
        }

        List<Long> answerIds = comments.stream()
                .map(BlogComments::getAnswerId)
                .filter(id -> id != null && id > 0)
                .distinct()
                .collect(Collectors.toList());

        // 被回复评论 -> 它属于谁
        Map<Long, Long> answerUserMap = listByIds(answerIds).stream()
                .collect(Collectors.toMap(BlogComments::getId, BlogComments::getUserId));

        // 被回复人 -> 昵称
        List<Long> targetUserIds = answerUserMap.values().stream()
                .distinct()
                .collect(Collectors.toList());

        Map<Long, String> nickMap = userService.listByIds(targetUserIds)
                .stream()
                .collect(Collectors.toMap(User::getId, User::getNickName));

        comments.forEach(c -> {
            Long targetUserId = answerUserMap.get(c.getAnswerId());

            c.setReplyToNickName(targetUserId == null
                    ? "该评论已删除"
                    : nickMap.getOrDefault(targetUserId, DEFAULT_AUTHOR_NAME));
        });
    }


    /**
     * 分页查询我收到的消息：我笔记下的评论 + 别人对我评论的回复
     */
    @Override
    public Result queryReceivedMessages(Integer current) {
        Long userId = UserHolder.getUser().getId();

        // 1. 查我发布的笔记，只要 id
        // query内部固定用当前 Service 的 baseMapper，之前删笔记级联删评论，这里再反向注入 IBlogService 就循环依赖了
        List<Blog> myBlogs = blogMapper.selectList(new QueryWrapper<Blog>()
                .eq("user_id", userId)
                .select("id"));

        // 语义扩成"我收到的消息"后，没笔记不代表没消息：别人可能回复过我的评论。
        // 只是判空，不需要把回复整行查出来，count 一下就够；自己回自己的不算
        boolean hasReply = count(new QueryWrapper<BlogComments>()
                .eq("reply_user_id", userId)
                .ne("user_id", userId)) > 0;

        if (myBlogs.isEmpty() && !hasReply) {
            return Result.ok(new PageResult<>(Collections.emptyList(), false));
        }

        List<Long> blogIds = myBlogs.stream()
                .map(Blog::getId)
                .collect(Collectors.toList());

        // 2. 消息两路：我笔记下的评论（blog_id IN，命中 idx_blog_time） + 别人对我评论的回复
        Page<BlogComments> page = query()
                .ne("user_id", userId)
                .eq("status", 0)
                .and(w -> w.in(!blogIds.isEmpty(), "blog_id", blogIds)
                        .or(!blogIds.isEmpty())
                        .eq("reply_user_id", userId))
                .orderByDesc("create_time")
                .orderByDesc("id")
                .page(new Page<>(normalizeCurrent(current), SystemConstants.MAX_PAGE_SIZE));

        List<BlogComments> records = page.getRecords();

        // 回复消息的标记：消息页据此把"评论了《xx》"换成"回复了你"
        records.forEach(c -> c.setReplyToMe(userId.equals(c.getReplyUserId())));

        // 来源标题不能只按"我的笔记"取：被回复的消息都挂在别人的笔记下，
        // 这里按本页实际出现的 blogId 统一补，两路都能拿到标题
        fillCommentUserBatch(records, queryBlogTitleMap(records));

        return Result.ok(new PageResult<>(records, page.getCurrent() < page.getPages()));
    }

    /**
     * 按这一页消息实际出现的 blogId 批量查来源笔记标题；没有消息返回空 Map
     */
    private Map<Long, String> queryBlogTitleMap(List<BlogComments> comments) {
        if (comments.isEmpty()) {
            return Collections.emptyMap();
        }

        List<Long> blogIds = comments.stream()
                .map(BlogComments::getBlogId)
                .distinct()
                .collect(Collectors.toList());

        return blogMapper.selectList(new QueryWrapper<Blog>()
                        .in("id", blogIds)
                        .select("id", "title"))
                .stream()
                .collect(Collectors.toMap(Blog::getId, Blog::getTitle));
    }

    /**
     * 批量补评论人昵称/头像，避免逐条查用户；blogTitleMap 不为 null 时顺带填来源笔记标题
     */
    private void fillCommentUserBatch(List<BlogComments> comments, Map<Long, String> blogTitleMap) {
        if (comments.isEmpty()) {
            return;
        }

        List<Long> userIds = comments.stream()
                .map(BlogComments::getUserId)
                .distinct()
                .collect(Collectors.toList());

        Map<Long, User> userMap = userService.listByIds(userIds)
                .stream()
                .collect(Collectors.toMap(User::getId, user -> user));

        comments.forEach(c -> {
            User user = userMap.get(c.getUserId());
            if (user == null) {
                c.setNickName(DEFAULT_AUTHOR_NAME).setIcon(DEFAULT_AUTHOR_ICON);
            } else {
                c.setNickName(user.getNickName()).setIcon(user.getIcon());
            }

            if (blogTitleMap != null) {
                c.setBlogTitle(blogTitleMap.get(c.getBlogId()));
            }
        });
    }

    /**
     * 页码归一到 >=1，避免 skip 负数
     */
    private int normalizeCurrent(Integer current) {
        return current == null || current < 1 ? 1 : current;
    }

    /**
     * 批量填充当前用户对这页评论的点赞状态
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void fillCommentLikedBatch(List<BlogComments> comments) {
        UserDTO user = UserHolder.getUser();

        if (user == null || comments.isEmpty()) {
            return;
        }

        String member = user.getId().toString();

        // pipeline 一次发出所有 ZSCORE，结果按命令顺序返回，避免逐条往返
        // 用 pipeline 而不是 MULTI，pipeline 更轻（这里只读）；MULTI 是事务语义，没必要。
        List<Object> scores = stringRedisTemplate.executePipelined(new SessionCallback<Object>() {
            @Override
            public Object execute(RedisOperations operations) {
                for (BlogComments comment : comments) {
                    operations.opsForZSet().score(RedisConstants.COMMENT_LIKED_KEY + comment.getId(), member);
                }
                return null;
            }
        });

        for (int i = 0; i < comments.size(); i++) {
            comments.get(i).setIsLike(scores.get(i) != null);
        }
    }


    /**
     * 统计我收到的未读消息数（消息红点用）
     */
    @Override
    public Result queryUnreadCount() {
        Long userId = UserHolder.getUser().getId();

        // 已读水位：id 大于它的评论算未读
        User user = userService.getById(userId);
        long notifyReadId = user == null || user.getNotifyReadId() == null
                ? 0L : user.getNotifyReadId();

        List<Long> blogIds = queryMyBlogIds(userId);

        // 两路：我笔记下的评论 + 别人对我评论的回复
        // blogIds 为空时不能拼 IN ()，所以 in / or 都加条件
        long total = count(new QueryWrapper<BlogComments>()
                .ne("user_id", userId)
                .eq("status", 0)
                .and(w -> w.in(!blogIds.isEmpty(), "blog_id", blogIds)
                        .or(!blogIds.isEmpty())
                        .eq("reply_user_id", userId))
                .gt("id", notifyReadId));

        return Result.ok(total);
    }


    /**
     * "已读"的判定是"进过消息页"，不是"看过某一条"
     */
    @Override
    public Result markAllReceivedRead() {
        Long userId = UserHolder.getUser().getId();

        // 抬自己的水位——评论 id 大于水位的算未读，进过消息页 = 全读。
        // 空表时 coalesce 兜底为 0，避免给 NOT NULL 列写 NULL
        userService.update()
                .setSql("notify_read_id = (select coalesce(max(id), 0) from tb_blog_comments)")
                .eq("id", userId)
                .update();

        return Result.ok();
    }

    /**
     * 查我发布的所有笔记 id；没有笔记返回空集合
     */
    private List<Long> queryMyBlogIds(Long userId) {
        return blogMapper.selectList(new QueryWrapper<Blog>()
                        .eq("user_id", userId)
                        .select("id"))
                .stream()
                .map(Blog::getId)
                .collect(Collectors.toList());
    }


    /**
     * 点赞 / 取消点赞评论（同一接口切换）
     */
    @Override
    public Result likeComment(Long id) {
        // 1. 查评论；不存在或被禁止查看（status 非 0）都不能点赞
        BlogComments comment = getById(id);

        if (comment == null || Boolean.TRUE.equals(comment.getStatus())) {
            return Result.fail("评论不存在");
        }

        // 2. 取 userId
        Long userId = UserHolder.getUser().getId();

        String key = RedisConstants.COMMENT_LIKED_KEY + id;
        String member = userId.toString();

        // 3. 尝试点赞
        Boolean added;
        try {
            added = stringRedisTemplate.opsForZSet()
                    .add(key, member, System.currentTimeMillis());
        } catch (Exception e) {
            log.error("点赞失败：写入 Redis 异常，commentId={}, userId={}", id, userId, e);

            return Result.fail("点赞失败，请稍后重试");
        }

        if (Boolean.TRUE.equals(added)) {
            if (!increasedLiked(id)) {
                rollbackRedis(key, member, false);

                return Result.fail("点赞失败，请稍后重试");
            }

            return Result.ok();
        }

        // 4.取消点赞
        Long removed;
        try {
            // 脚本内完成 ZREM + 空集合删除，返回真正移除的成员数
            removed = stringRedisTemplate.execute(
                    UNLIKE_SCRIPT,
                    Collections.singletonList(key),
                    member);
        } catch (Exception e) {
            // 同上，Redis 写入失败时 DB 还没动
            log.error("取消点赞失败：写入 Redis 异常，commentId={}, userId={}", id, userId, e);

            return Result.fail("取消点赞失败，请稍后重试");
        }

        if (removed > 0) {
            if (!decreasedLiked(id)) {
                // 失败，把成员加回集合
                rollbackRedis(key, member, true);

                return Result.fail("取消点赞失败，请稍后重试");
            }

            return Result.ok();
        }

        return Result.ok();
    }

    private boolean increasedLiked(Long commentId) {
        try {
            boolean updated = update()
                    .setSql("liked = liked + 1")
                    .eq("id", commentId)
                    .update();

            if (!updated) {
                log.warn("点赞计数 +1 未命中任何行，评论可能不存在，commentId={}", commentId);
            }

            return updated;
        } catch (Exception e) {
            log.error("点赞计数 +1 异常，commentId={}", commentId, e);
            return false;
        }
    }

    private boolean decreasedLiked(Long commentId) {
        try {
            boolean updated = update()
                    .setSql("liked = liked - 1")
                    .eq("id", commentId)
                    .gt("liked", 0)
                    .update();

            if (!updated) {
                log.warn("点赞计数 -1 未命中任何行，评论可能不存在，commentId={}", commentId);
            }

            return updated;
        } catch (Exception e) {
            log.error("点赞计数 -1 异常，commentId={}", commentId, e);
            return false;
        }
    }

    /**
     * 回滚 Redis 点赞集合：DB 更新失败时补偿，失败会重试
     *
     * @param addBack true 表示把成员加回集合（DB - 1 失败）；false 表示把成员移出集合（DB + 1 失败）
     */
    private void rollbackRedis(String key, String member, boolean addBack) {
        for (int i = 0; i < REDIS_ROLLBACK_RETRY_TIMES; i++) {
            try {
                if (addBack) {
                    stringRedisTemplate.opsForZSet().add(key, member, System.currentTimeMillis());
                } else {
                    // 撤销点赞同样走脚本，集合因此变空时一并删除 key
                    stringRedisTemplate.execute(UNLIKE_SCRIPT, Collections.singletonList(key), member);
                }

                log.warn("DB 点赞计数更新失败，已回滚 Redis 集合，key={}, member={}, addBack={}", key, member, addBack);
                return;
            } catch (Exception e) {
                log.warn("回滚 Redis 集合失败（第 {}/{} 次），key={}, member={}",
                        i + 1, REDIS_ROLLBACK_RETRY_TIMES, key, member, e);
            }
        }

        log.error("回滚 Redis 集合最终失败，数据可能不一致，需人工对账，key={}, member={}, addBack={}",
                key, member, addBack);
    }


    /**
     * 删除评论：只能删自己的；删一级评论时整楼删除（连同其下所有回复）
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Result deleteComment(Long id) {
        // 1. 查评论
        BlogComments comment = getById(id);

        if (comment == null) {
            return Result.fail("评论不存在");
        }

        // 2. 校验作者：只能删自己的评论
        Long userId = UserHolder.getUser().getId();

        if (!userId.equals(comment.getUserId())) {
            return Result.fail("只能删除自己的评论");
        }

        // 3. 收集本次要删的全部 id（deleteIds），顺便统计其中"可见"的有多少条：
        // 已隐藏的评论在隐藏时已经从计数里扣过，删除时不能再扣第二次
        List<Long> deleteIds = new ArrayList<>();
        deleteIds.add(id);
        int visibleCount = Boolean.TRUE.equals(comment.getStatus()) ? 0 : 1;

        if (comment.getParentId() == 0) {
            // 当前是一级评论：整楼删除，连同 parent_id = id 的所有回复
            List<BlogComments> replies = query()
                    .select("id", "status")
                    .eq("parent_id", id)
                    .list();

            for (BlogComments reply : replies) {
                deleteIds.add(reply.getId());

                if (!Boolean.TRUE.equals(reply.getStatus())) {
                    visibleCount++;
                }
            }
        }

        // 4. 批量删除；实际删除条数和预期不一致说明有行被并发删掉，
        // 抛异常让整笔回滚，避免计数和真实删除数对不上
        int deleted = baseMapper.deleteBatchIds(deleteIds);

        if (deleted != deleteIds.size()) {
            throw new IllegalStateException("部分评论已被删除，请重试");
        }

        // 5. 计数只扣"可见"的条数；整楼都是隐藏评论时无需改计数
        if (visibleCount > 0) {
            int countUpdated = blogMapper.update(null, new UpdateWrapper<Blog>()
                    .eq("id", comment.getBlogId())
                    .ge("comments", visibleCount)
                    .setSql("comments = comments - " + visibleCount));

            if (countUpdated == 0) {
                throw new IllegalStateException("笔记已被删除");
            }
        }

        // 6. 事务提交后逐条清 comment:liked:{id}
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                for (Long commentId : deleteIds) {
                    try {
                        stringRedisTemplate.delete(RedisConstants.COMMENT_LIKED_KEY + commentId);
                    } catch (Exception e) {
                        log.error("删除评论后清理点赞集合失败，commentId={}", commentId, e);
                    }
                }
            }
        });

        return Result.ok();
    }


    /**
     * 设置评论可见性：只有笔记作者可以隐藏/恢复自己笔记下的评论
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Result setCommentVisible(Long id, Boolean visible) {
        // 1. 参数与评论校验
        if (visible == null) {
            return Result.fail("可见状态不能为空");
        }

        BlogComments comment = getById(id);
        if (comment == null) {
            return Result.fail("评论不存在");
        }

        // 2. 只有笔记作者能隐藏/恢复评论
        Blog blog = blogMapper.selectById(comment.getBlogId());
        if (blog == null) {
            return Result.fail("笔记不存在");
        }

        if (!isBlogAuthor(blog)) {
            return Result.fail("只能操作自己笔记下的评论");
        }

        // 3. 状态没变直接返回，避免重复改计数
        boolean hidden = Boolean.TRUE.equals(comment.getStatus());
        if (hidden == !visible) {
            return Result.ok();
        }

        // 4. 更新评论状态：0 正常，1 禁止查看
        if (!update()
                .set("status", visible ? 0 : 1)
                .eq("id", id)
                .update()) {
            return Result.fail("评论不存在");
        }

        // 5. 同步笔记的可见评论数
        int countUpdated = visible
                ? blogMapper.update(null, new UpdateWrapper<Blog>()
                                          .eq("id", comment.getBlogId())
                                          .setSql("comments = coalesce(comments, 0) + 1"))
                : blogMapper.update(null, new UpdateWrapper<Blog>()
                                          .eq("id", comment.getBlogId())
                                          .gt("comments", 0)
                                          .setSql("comments = comments - 1"));

        if (countUpdated == 0) {
            // 前面已校验笔记存在，这里只可能是并发删除了笔记
            throw new IllegalStateException("笔记已被删除");
        }

        return Result.ok();
    }

    /**
     * 当前登录用户是否为该笔记的作者；笔记不存在返回 false
     */
    private boolean isBlogAuthor(Blog blog) {
        return blog != null && blog.getUserId().equals(UserHolder.getUser().getId());
    }
}
