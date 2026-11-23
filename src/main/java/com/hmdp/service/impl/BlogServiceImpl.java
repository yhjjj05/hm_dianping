package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Blog;
import com.hmdp.entity.User;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.service.IBlogService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {

    private final IUserService userService;

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * Redis 回滚重试次数：ZADD / ZREM 幂等，失败可安全重试
     */
    private static final int REDIS_ROLLBACK_RETRY_TIMES = 3;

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

        // 查询用户
        records.forEach(blog -> {
            this.queryBlogUser(blog);
            this.isBlogLiked(blog);
        });

        return Result.ok(records);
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
        Long userId = blog.getUserId();

        User user = userService.getById(userId);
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

        if (removed != null && removed > 0) {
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
     * 查询笔记点赞排行 Top5
     */
    @Override
    public Result queryBlogLikesTop5(Long id) {
        // 1.查询top5点赞用户
        Set<String> top5 = stringRedisTemplate.opsForZSet()
                .range(RedisConstants.BLOG_LIKED_KEY + id, 0, 4);

        if (top5 == null || top5.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }

        // 2.解析出用户id
        List<Long> ids = top5
                .stream()
                .map(Long::valueOf)
                .collect(Collectors.toList());

        // 3.根据id查询用户
        String idStr = StrUtil.join(",", ids);

        // MySQL的FIELD(id, 3,7,9) 返回id在参数列表中的位置（3→1、7→2、9→3），按它排序就能保持Redis ZSet返回的顺序
        // 如果不用它，IN查询默认按主键升序返回
        List<UserDTO> userDTOS = userService.query()
                .in("id", ids).last("order by field(id," + idStr + ")")
                .list()
                .stream()
                .map(user -> BeanUtil.copyProperties(user, UserDTO.class))
                .collect(Collectors.toList());

        // 4.返回
        return Result.ok(userDTOS);
    }
}













