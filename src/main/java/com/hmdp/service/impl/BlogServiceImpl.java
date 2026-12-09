package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.pojo.dto.BlogSubmitDTO;
import com.hmdp.common.Result;
import com.hmdp.pojo.result.PageResult;
import com.hmdp.pojo.result.ScrollResult;
import com.hmdp.pojo.dto.UserDTO;
import com.hmdp.pojo.entity.Blog;
import com.hmdp.pojo.entity.BlogComments;
import com.hmdp.pojo.entity.Follow;
import com.hmdp.pojo.entity.Shop;
import com.hmdp.pojo.entity.User;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.service.*;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.common.constant.RedisConstants;
import com.hmdp.common.constant.SystemConstants;
import com.hmdp.common.UserHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {


    // 笔记（达人探店）功能：
    // 1. 发布笔记：DTO 注解校验字段、店铺必须存在、图片路径不超长 → 写 tb_blog；
    //    按笔记评分重算店铺的评价数（笔记数）和评分（星级均值），再查作者粉丝，
    //    逐个 ZADD 到 feed:{followerId}（score=发布时间），
    //    顺手 removeRange 裁剪，每个收件箱只留最近 FEED_MAX_SIZE 条
    // 2. 笔记列表：我的笔记、指定用户的笔记（他人主页）、热门笔记，均分页查询；
    //    热门榜用 IN 批量查作者、pipeline 批量查点赞状态
    // 3. 笔记详情：不存在返回失败；作者被删时显示默认昵称头像
    // 4. 删除笔记：只能删自己的，事务内删笔记和评论，并重算店铺统计；提交后（afterCommit）
    //    删除点赞集合，并从每个粉丝的 feed 里 ZREM 这条笔记
    // 5. 点赞 Top5：reverseRange 取最近点赞的 5 人，用 FIELD 保持顺序
    // 6. Feed 流：滚动分页读 feed:{userId}，返回 list + minTime/offset 两个游标；
    //    没有更多数据时也返回空 ScrollResult，前端统一按 list 判空
    // 7. 店铺评价：按 shopId 分页查笔记（发布时间倒序），批量填充作者和点赞状态；
    //    店铺的 comments/score 由发布、删除笔记时按 tb_blog 重算，缓存等到事务提交后再删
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


    private final IUserService userService;

    private final IShopService shopService;

    private final IBlogCommentsService blogCommentsService;

    private final IFollowService followService;

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * Redis 回滚重试次数：ZADD / ZREM 幂等，失败可安全重试
     */
    private static final int REDIS_ROLLBACK_RETRY_TIMES = 3;

    /**
     * 笔记作者已被删除时的默认展示
     */
    private static final String DEFAULT_AUTHOR_NAME = "用户已注销";
    private static final String DEFAULT_AUTHOR_ICON = "/imgs/icons/default-icon.png";

    /**
     * Feed 流滚动分页每页条数
     */
    private static final int FEED_PAGE_SIZE = 2;

    /**
     * 每个收件箱最多保留的笔记条数：超出部分按时间从旧到新裁掉，
     * 防止 feed:{userId} 随关注对象发文无限增长
     */
    private static final int FEED_MAX_SIZE = 1000;


    /**
     * 取消点赞：ZREM 后集合为空则删除 key，避免空 ZSet 永久残留
     * ZCARD 返回集合当前成员数；key 不存在时返回 0
     * KEYS[1]：blog:liked:{blogId}；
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
     * 发布探店笔记：字段格式校验由 BlogSubmitDTO 上的注解完成，这里只做业务校验并保存
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Result saveBlog(BlogSubmitDTO dto) {
        // 1.业务校验：店铺必须存在
        if (shopService.getById(dto.getShopId()) == null) {
            return Result.fail("店铺不存在");
        }

        // 2.拼回数据库要求的逗号分隔格式，并防止超长路径撞 varchar(2048)
        String images = String.join(",", dto.getImages());
        if (images.length() > 2048) {
            return Result.fail("图片信息过长");
        }

        // 3.组装实体：显式赋值，避免 copyProperties 按名拷贝时静默丢字段
        Blog blog = new Blog();
        blog.setTitle(dto.getTitle());
        blog.setContent(dto.getContent());
        blog.setImages(images);
        blog.setShopId(dto.getShopId());
        blog.setRating(dto.getRating());

        // 4.用户 id 由服务端填充，不接受客户端传入
        Long userId = UserHolder.getUser().getId();
        blog.setUserId(userId);

        // 5.保存探店笔记
        if (!save(blog)) {
            return Result.fail("发布失败，请稍后重试");
        }

        // 6.按新笔记重算店铺的评价数和评分
        refreshShopStats(dto.getShopId());

        // 7.查询笔记作者的粉丝（tb_follow 中 follow_user_id = 作者 的行，user_id 才是粉丝）
        List<Follow> followers = followService.query()
                .eq("follow_user_id", userId)
                .list();

        // 8.推送笔记id给所有粉丝
        for (Follow follower : followers) {
            // 8.1.获取粉丝id：行里的 user_id 是关注者
            Long followerId = follower.getUserId();
            String feedKey = RedisConstants.FEED_KEY + followerId;

            // 8.2.推送
            stringRedisTemplate.opsForZSet().add(feedKey,
                    blog.getId().toString(), System.currentTimeMillis());

            // 8.3.裁剪：只保留最近 FEED_MAX_SIZE 条
            // ZSet 按 score 升序排，0 是最旧的一条，-1 是最新的一条；0 到 -(N+1) 即"除最近 N 条外全删"
            stringRedisTemplate.opsForZSet().removeRange(feedKey, 0, -(FEED_MAX_SIZE + 1));
        }

        // 9.返回id
        return Result.ok(blog.getId());
    }


    /**
     * 删除笔记：只能删除自己的，同时清理评论和点赞集合
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Result deleteBlog(Long id) {
        Blog blog = getById(id);
        if (blog == null) {
            return Result.fail("笔记不存在");
        }

        Long userId = UserHolder.getUser().getId();
        if (!blog.getUserId().equals(userId)) {
            return Result.fail("只能删除自己的笔记");
        }

        // 删除笔记及其评论
        removeById(id);
        blogCommentsService.remove(new QueryWrapper<BlogComments>()
                .eq("blog_id", id));

        // 删除后按剩余笔记重算店铺的评价数和评分
        refreshShopStats(blog.getShopId());

        // 查询笔记作者的粉丝
        List<Long> followerIds = followService.query()
                .eq("follow_user_id", userId)
                .list()
                .stream()
                .map(Follow::getUserId)
                .distinct()
                .collect(Collectors.toList());

        // 事务提交后再清理缓存，避免事务回滚时缓存已被删除
        // 把回调对象（afterCommit）登记到当前事务上，不会立即执行
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                // 点赞集合和 feed 是两份互不相关的数据，分开捕获，一个失败不影响另一个
                try {
                    stringRedisTemplate.delete(RedisConstants.BLOG_LIKED_KEY + id);
                } catch (Exception e) {
                    log.error("删除笔记后清理点赞集合失败，blogId={}", id, e);
                }

                // 从每个粉丝的收件箱里摘掉这条：只删成员，不能删整个 key
                try {
                    for (Long followerId : followerIds) {
                        stringRedisTemplate.opsForZSet()
                                .remove(RedisConstants.FEED_KEY + followerId, id.toString());
                    }
                } catch (Exception e) {
                    log.error("删除笔记后清理粉丝 feed 失败，blogId={}, followerIds={}", id, followerIds, e);
                }
            }
        });

        return Result.ok();
    }

    /**
     * 按 tb_blog 重算店铺的评价数（笔记数）和评分（星级均值），并让店铺缓存失效
     */
    private void refreshShopStats(Long shopId) {
        shopService.update(new UpdateWrapper<Shop>()
                .setSql("comments = (select count(*) from tb_blog where shop_id = " + shopId + ")")
                .setSql("score = coalesce((select round(avg(rating)) from tb_blog where shop_id = "
                        + shopId + "), 0)")
                .eq("id", shopId));

        evictShopCacheAfterCommit(shopId);
    }

    /**
     * 事务提交后再删店铺缓存；没有事务时直接删
     */
    private void evictShopCacheAfterCommit(Long shopId) {
        // 返回 true 说明当前代码正在一个@Transactional方法里
        // refreshShopStats 刚刚用 update 改了 tb_shop，但事务还没提交，其他线程还看不到新值
        // 如果这时候马上删缓存，别的请求查不到缓存就会回源读库，读到的还是提交前的旧comments/score
        // 所以这里不立刻删，通过 registerSynchronization 注册一个回调，Spring 在事务 commit 成功之后才调用
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        stringRedisTemplate.delete(RedisConstants.CACHE_SHOP_KEY + shopId);
                    } catch (Exception e) {
                        log.error("重算店铺统计后清理缓存失败，shopId={}", shopId, e);
                    }
                }
            });
        } else {
            stringRedisTemplate.delete(RedisConstants.CACHE_SHOP_KEY + shopId);
        }
    }


    /**
     * 分页查询当前登录用户的笔记
     */
    @Override
    public Result queryMyBlog(Integer current) {
        // 获取登录用户
        UserDTO user = UserHolder.getUser();

        // 根据用户查询
        Page<Blog> page = query()
                .eq("user_id", user.getId())
                .orderByDesc("create_time")
                .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));

        // 获取当前页数据
        List<Blog> records = page.getRecords();
        return Result.ok(records);
    }


    /**
     * 分页查询热门笔记（按点赞数倒序），并填充作者昵称和头像
     */
    @Override
    public Result queryHotBlog(Integer current) {
        // 根据用户查询
        Page<Blog> page = query()
                .orderByDesc("liked")
                .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));

        // 获取当前页数据
        List<Blog> records = page.getRecords();

        // 批量填充作者信息和当前用户的点赞状态
        fillBlogUserBatch(records);
        fillBlogLikedBatch(records);

        return Result.ok(records);
    }


    /**
     * 按关键字分页搜索笔记：标题或内容包含关键字，按发布时间倒序
     */
    @Override
    public Result searchBlog(String keyword, Integer current) {
        // 去首尾空白
        String key = StrUtil.trim(keyword);
        if (StrUtil.isBlank(key)) {
            return Result.fail("请输入搜索内容");
        }

        int pageNo = (current == null || current < 1) ? 1 : current;
        Page<Blog> page = query()
                .like("title", key).or().like("content", key)
                .orderByDesc("create_time")
                .page(new Page<>(pageNo, SystemConstants.MAX_PAGE_SIZE));

        List<Blog> records = page.getRecords();

        // 批量填充作者信息和当前用户的点赞状态
        fillBlogUserBatch(records);
        fillBlogLikedBatch(records);

        return Result.ok(new PageResult<>(records, page.getCurrent() < page.getPages()));
    }

    /**
     * 批量填充笔记作者昵称和头像
     */
    private void fillBlogUserBatch(List<Blog> blogs) {
        if (blogs.isEmpty()) {
            return;
        }

        List<Long> userIds = blogs.stream()
                .map(Blog::getUserId)
                .distinct()
                .collect(Collectors.toList());

        // 一次 IN 查询取回全部作者，避免每条笔记单独查一次用户
        Map<Long, User> userMap = userService.listByIds(userIds).stream()
                .collect(Collectors.toMap(User::getId, user -> user));

        blogs.forEach(blog -> fillBlogUser(blog, userMap.get(blog.getUserId())));
    }

    /**
     * 批量填充当前用户对这页笔记的点赞状态
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void fillBlogLikedBatch(List<Blog> blogs) {
        UserDTO user = UserHolder.getUser();

        if (user == null || blogs.isEmpty()) {
            return;
        }

        String member = user.getId().toString();

        // pipeline 一次发出所有 ZSCORE，结果按命令顺序返回，避免逐条往返
        // 用 pipeline 而不是 MULTI，pipeline 更轻（这里只读）；MULTI 是事务语义，没必要。
        List<Object> scores = stringRedisTemplate.executePipelined(new SessionCallback<Object>() {
            @Override
            public Object execute(RedisOperations operations) {
                for (Blog blog : blogs) {
                    operations.opsForZSet().score(RedisConstants.BLOG_LIKED_KEY + blog.getId(), member);
                }
                return null;
            }
        });

        for (int i = 0; i < blogs.size(); i++) {
            blogs.get(i).setIsLike(scores.get(i) != null);
        }
    }


    /**
     * 根据 id 查询笔记详情，不存在则返回失败，并填充作者昵称和头像
     */
    @Override
    public Result queryBlogById(Long id) {
        Blog blog = getById(id);

        if (blog == null) {
            return Result.fail("该博客不存在");
        }

        queryBlogUser(blog);
        isBlogLiked(blog);

        return Result.ok(blog);
    }

    /**
     * 查询笔记作者，填充昵称和头像
     */
    private void queryBlogUser(Blog blog) {
        // 查的是tb_blog
        User user = userService.getById(blog.getUserId());
        fillBlogUser(blog, user);
    }

    /**
     * 填充笔记作者昵称和头像，作者不存在时使用默认值
     */
    private void fillBlogUser(Blog blog, User user) {
        if (user == null) {
            blog.setName(DEFAULT_AUTHOR_NAME);
            blog.setIcon(DEFAULT_AUTHOR_ICON);
            return;
        }

        blog.setName(user.getNickName());
        blog.setIcon(user.getIcon());
    }

    /**
     * 判断当前用户是否已点赞该笔记，结果写入 blog.isLike
     */
    private void isBlogLiked(Blog blog) {
        UserDTO user = UserHolder.getUser();

        // 用户未登录无需查询是否点赞
        if (user == null) {
            return;
        }

        Long userId = user.getId();

        Double score = stringRedisTemplate.opsForZSet()
                .score(RedisConstants.BLOG_LIKED_KEY + blog.getId(), userId.toString());

        blog.setIsLike(score != null);
    }


    /**
     * 点赞笔记：已点赞则取消，未点赞则点赞
     */
    @Override
    public Result likeBlog(Long id) {
        // 1.获取当前用户
        Long userId = UserHolder.getUser().getId();
        String key = RedisConstants.BLOG_LIKED_KEY + id;
        String member = userId.toString();

        // 2.尝试点赞：成员不存在时 ZADD 真正新增并返回 true；已存在时返回 false（并刷新其 score）
        Boolean added;
        try {
            added = stringRedisTemplate.opsForZSet()
                    .add(key, member, System.currentTimeMillis());
        } catch (Exception e) {
            // Redis 写入失败时 DB 还没动，不存在一致性问题，直接提示用户重试
            log.error("点赞失败：写入 Redis 异常，blogId={}, userId={}", id, userId, e);

            return Result.fail("点赞失败，请稍后重试");
        }

        if (Boolean.TRUE.equals(added)) {
            // 3.点赞：DB 计数 + 1
            if (!increaseLiked(id)) {
                // 失败，把刚加入的成员移出集合
                rollbackRedis(key, member, false);

                return Result.fail("点赞失败，请稍后重试");
            }

            return Result.ok();
        }

        // 4.取消点赞：并发下成员可能刚被其他请求删掉，ZREM 返回真正删除的个数（0 或 1）
        Long removed;
        try {
            // 脚本内完成 ZREM + 空集合删除，返回真正移除的成员数
            removed = stringRedisTemplate.execute(
                    UNLIKE_SCRIPT,
                    Collections.singletonList(key),
                    member);
        } catch (Exception e) {
            // 同上，Redis 写入失败时 DB 还没动
            log.error("取消点赞失败：写入 Redis 异常，blogId={}, userId={}", id, userId, e);

            return Result.fail("取消点赞失败，请稍后重试");
        }

        if (removed > 0) {
            // 5.DB 计数 - 1
            if (!decreaseLiked(id)) {
                // 失败，把成员加回集合
                rollbackRedis(key, member, true);

                return Result.fail("取消点赞失败，请稍后重试");
            }
        }

        return Result.ok();
    }

    /**
     * 点赞计数 +1，返回是否更新成功
     */
    private boolean increaseLiked(Long blogId) {
        try {
            boolean isSuccess = update()
                    .setSql("liked = liked + 1")
                    .eq("id", blogId)
                    .update();

            if (!isSuccess) {
                log.warn("点赞计数 +1 未命中任何行，笔记可能不存在，blogId={}", blogId);
            }

            return isSuccess;
        } catch (Exception e) {
            log.error("点赞计数 +1 异常，blogId={}", blogId, e);
            return false;
        }
    }

    /**
     * 点赞计数 -1，返回是否更新成功
     * <p>
     * gt("liked", 0) 防止 UNSIGNED 列被减成负数报错
     */
    private boolean decreaseLiked(Long blogId) {
        try {
            boolean isSuccess = update()
                    .setSql("liked = liked - 1")
                    .eq("id", blogId)
                    .gt("liked", 0)
                    .update();
            if (!isSuccess) {
                log.warn("点赞计数 -1 未命中任何行，笔记不存在或计数已为 0，blogId={}", blogId);
            }
            return isSuccess;
        } catch (Exception e) {
            log.error("点赞计数 -1 异常，blogId={}", blogId, e);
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
     * 查询最近点赞的 Top5 用户
     */
    @Override
    public Result queryBlogLikesTop5(Long id) {
        // 1.按 score（点赞时间戳）倒序取最近点赞的 top5
        Set<String> top5 = stringRedisTemplate.opsForZSet()
                .reverseRange(RedisConstants.BLOG_LIKED_KEY + id, 0, 4);

        if (top5 == null || top5.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }

        // 2.解析出用户id
        List<Long> userIds = top5
                .stream()
                .map(Long::valueOf)
                .collect(Collectors.toList());

        // 3.根据id查询用户；IN 不保证顺序，查完按 userIds 重排以保持 Redis ZSet 的顺序
        Map<Long, User> userMap = userService.listByIds(userIds)
                .stream()
                .collect(Collectors.toMap(User::getId, user -> user));

        // 3.1 自愈：redis 里有、库里已查不到的 id，从 redis 中摘掉，下次查询不再少条
        List<String> missing = userIds.stream()
                .filter(userId -> !userMap.containsKey(userId))
                .map(String::valueOf)
                .collect(Collectors.toList());

        if (!missing.isEmpty()) {
            stringRedisTemplate.opsForZSet().remove(RedisConstants.BLOG_LIKED_KEY + id,
                    (Object[]) missing.toArray(new String[0]));
        }

        List<UserDTO> userDTOS = userIds.stream()
                .map(userMap::get)
                .filter(Objects::nonNull)
                .map(user -> BeanUtil.copyProperties(user, UserDTO.class))
                .collect(Collectors.toList());

        // 4.返回
        return Result.ok(userDTOS);
    }


    /**
     * 分页查询指定用户的笔记（他人主页）
     */
    @Override
    public Result queryBlogByUserId(Long userId, Integer current) {
        if (userId == null) {
            return Result.fail("用户 id 不能为空");
        }

        Page<Blog> page = query()
                .eq("user_id", userId)
                .orderByDesc("create_time")
                .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));

        return Result.ok(page.getRecords());
    }


    /**
     * 滚动分页查询当前用户关注的笔记（Feed 流），按发布时间倒序返回
     */
    @Override
    public Result queryBlogOfFollow(Long max, Integer offset) {
        // 1.获取当前用户
        Long userId = UserHolder.getUser().getId();

        // 2.查询收件箱
        Set<ZSetOperations.TypedTuple<String>> typedTuples = stringRedisTemplate.opsForZSet()
                .reverseRangeByScoreWithScores(RedisConstants.FEED_KEY + userId, 0, max, offset, FEED_PAGE_SIZE);

        // 没有数据也返回空 ScrollResult（而不是 data=null），前端可以统一按 list 判空
        if (typedTuples == null || typedTuples.isEmpty()) {
            ScrollResult empty = new ScrollResult();
            empty.setList(Collections.emptyList());
            empty.setMinTime(0L);
            empty.setOffset(1);
            return Result.ok(empty);
        }

        // 3.解析数据：blogId、minTime（时间戳）、offset
        List<Long> blogIds = new ArrayList<>(typedTuples.size());

        long minTime = 0;
        int os = 1;

        for (ZSetOperations.TypedTuple<String> tuple : typedTuples) {
            // 获取blogId
            blogIds.add(Long.valueOf(Objects.requireNonNull(tuple.getValue())));

            // 获取分数（时间戳）
            long time = Objects.requireNonNull(tuple.getScore()).longValue();
            if (time == minTime) {
                os++;
            } else {
                minTime = time;
                os = 1;
            }
        }

        // 4.根据id查询blog；IN 不保证顺序，查完按 blogIds 重排以保持 ZSet 的顺序
        Map<Long, Blog> blogMap = listByIds(blogIds)
                .stream()
                .collect(Collectors.toMap(Blog::getId, blog -> blog));

        // 4.1 自愈：feed 里有、库里已查不到的笔记 id，从收件箱摘掉，下次查询不再少条
        List<String> missing = blogIds.stream()
                .filter(blogId -> !blogMap.containsKey(blogId))
                .map(String::valueOf)
                .collect(Collectors.toList());

        if (!missing.isEmpty()) {
            stringRedisTemplate.opsForZSet().remove(RedisConstants.FEED_KEY + userId,
                    (Object[]) missing.toArray(new String[0]));
        }

        List<Blog> blogs = blogIds.stream()
                .map(blogMap::get)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());

        // 5.批量填充作者信息和当前用户的点赞状态
        fillBlogUserBatch(blogs);
        fillBlogLikedBatch(blogs);

        // 6.封装并返回
        ScrollResult r = new ScrollResult();
        r.setList(blogs);
        r.setOffset(os);
        r.setMinTime(minTime);

        return Result.ok(r);
    }


    /**
     * 分页查询指定店铺的笔记（店铺评价），按发布时间倒序
     */
    @Override
    public Result queryBlogByShopId(Long shopId, Integer current) {
        if (shopId == null) {
            return Result.fail("店铺 id 不能为空");
        }

        Page<Blog> page = query()
                .eq("shop_id", shopId)
                .orderByDesc("create_time")
                .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));

        List<Blog> records = page.getRecords();

        // 批量填充作者信息和当前用户的点赞状态
        fillBlogUserBatch(records);
        fillBlogLikedBatch(records);

        return Result.ok(records);
    }
}
