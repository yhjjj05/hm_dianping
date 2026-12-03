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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class BlogCommentsServiceImpl extends ServiceImpl<BlogCommentsMapper, BlogComments> implements IBlogCommentsService {


    // TODO
    // 评论功能：
    // 1. 发表评论：校验笔记存在 → 插入一级评论 → 同一事务内原子自增 tb_blog.comments
    // 2. 笔记评论列表：按 blog_id + 正常状态分页查，批量补评论人昵称/头像
    // 3. 收到的评论：先查我发布的笔记，再查这些笔记下别人发的评论，
    //    批量补评论人信息和来源笔记标题
    // 4. 未读红点：统计我笔记下别人发的未读评论数；进入消息页把收到的评论统一置为已读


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
        if (blogMapper.selectById(dto.getBlogId()) == null) {
            return Result.fail("笔记不存在");
        }

        // 2. 组装评论：本期只做一级评论，parent_id / answer_id 固定为 0
        BlogComments comment = new BlogComments()
                .setUserId(UserHolder.getUser().getId())
                .setBlogId(dto.getBlogId())
                .setParentId(0L)
                .setAnswerId(0L)
                .setContent(dto.getContent().trim())
                .setLiked(0)
                .setStatus(false)
                .setIsRead(false);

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

        Page<BlogComments> page = query()
                .eq("blog_id", blogId)
                .eq("status", 0)
                .orderByDesc("create_time")
                .orderByDesc("id")
                .page(new Page<>(normalizeCurrent(current), SystemConstants.MAX_PAGE_SIZE));

        List<BlogComments> records = page.getRecords();
        fillCommentUserBatch(records, null);
        fillCommentLikedBatch(records);

        return Result.ok(new PageResult<>(records, page.getCurrent() < page.getPages()));
    }


    /**
     * 分页查询我发布的笔记收到的评论
     */
    @Override
    public Result queryReceivedComments(Integer current) {
        Long userId = UserHolder.getUser().getId();

        // 1. 查我发布的笔记，只要 id 和标题；没有笔记直接返回空页
        // query内部固定用当前 Service 的 baseMapper，之前删笔记级联删评论，这里再反向注入 IBlogService 就循环依赖了
        List<Blog> myBlogs = blogMapper.selectList(new QueryWrapper<Blog>()
                .eq("user_id", userId)
                .select("id", "title"));
        if (myBlogs.isEmpty()) {
            return Result.ok(new PageResult<>(Collections.emptyList(), false));
        }

        Map<Long, String> blogTitleMap = myBlogs.stream()
                .collect(Collectors.toMap(Blog::getId, Blog::getTitle));
        List<Long> blogIds = new ArrayList<>(blogTitleMap.keySet());

        // 2. 这些笔记下别人发的评论；blog_id IN 会命中 idx_blog_time 索引
        Page<BlogComments> page = query()
                .in("blog_id", blogIds)
                .ne("user_id", userId)
                .eq("status", 0)
                .orderByDesc("create_time")
                .orderByDesc("id")
                .page(new Page<>(normalizeCurrent(current), SystemConstants.MAX_PAGE_SIZE));

        List<BlogComments> records = page.getRecords();
        fillCommentUserBatch(records, blogTitleMap);

        return Result.ok(new PageResult<>(records, page.getCurrent() < page.getPages()));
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

        comments.forEach(comment -> {
            User user = userMap.get(comment.getUserId());
            if (user == null) {
                comment.setNickName(DEFAULT_AUTHOR_NAME).setIcon(DEFAULT_AUTHOR_ICON);
            } else {
                comment.setNickName(user.getNickName()).setIcon(user.getIcon());
            }

            if (blogTitleMap != null) {
                comment.setBlogTitle(blogTitleMap.get(comment.getBlogId()));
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
     * 统计我发布的笔记收到的未读评论数（消息红点用）
     */
    @Override
    public Result queryUnreadCount() {
        Long userId = UserHolder.getUser().getId();

        List<Long> blogIds = queryMyBlogIds(userId);
        if (blogIds.isEmpty()) {
            return Result.ok(0L);
        }

        long total = count(new QueryWrapper<BlogComments>()
                .in("blog_id", blogIds)
                .ne("user_id", userId)
                .eq("status", 0)
                .eq("is_read", 0));

        return Result.ok(total);
    }


    /**
     * "已读"的判定是"进过消息页"，不是"看过某一条"
     */
    @Override
    public Result markAllReceivedRead() {
        Long userId = UserHolder.getUser().getId();

        List<Long> blogIds = queryMyBlogIds(userId);
        if (blogIds.isEmpty()) {
            return Result.ok();
        }

        update(new UpdateWrapper<BlogComments>()
                .in("blog_id", blogIds)
                .ne("user_id", userId)
                .eq("status", 0)
                .eq("is_read", 0)
                .set("is_read", 1));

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
     * 删除评论：只能删自己的，同时把笔记评论数 -1
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Result deleteComment(Long id) {
        // 1. 查评论
        BlogComments comment = getById(id);

        if (comment == null) {
            return Result.fail("评论不存在");
        }

        // 2. 校验作者
        Long userId = UserHolder.getUser().getId();

        if (!userId.equals(comment.getUserId())) {
            return Result.fail("只能删除自己的评论");
        }

        // 3. 删除评论行；并发下已被别人删掉时不再改计数，直接返回
        if (!removeById(id)) {
            return Result.fail("评论不存在");
        }

        // 4. 笔记评论数 -1
        int updated = blogMapper.update(null, new UpdateWrapper<Blog>()
                .eq("id", comment.getBlogId())
                .gt("comments", 0)
                .setSql("comments = comments - 1"));

        if (updated == 0) {
            // 校验之后笔记被并发删除：抛异常让本次删除一起回滚
            throw new IllegalStateException("笔记已被删除");
        }

        // 5. 事务提交后删 Redis 点赞集合
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    stringRedisTemplate.delete(RedisConstants.COMMENT_LIKED_KEY + id);
                } catch (Exception e) {
                    log.error("删除评论后清理点赞集合失败，commentId={}", id, e);
                }
            }
        });

        return Result.ok();
    }
}
