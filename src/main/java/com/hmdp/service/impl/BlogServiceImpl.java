package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.BooleanUtil;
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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {

    private final IUserService userService;

    private final StringRedisTemplate stringRedisTemplate;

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
     * 点赞笔记
     */
    @Override
    public Result likeBlog(Long id) {
        // 1.获取当前用户
        Long userId = UserHolder.getUser().getId();

        // 2.判断该用户是否已点赞
        Double score = stringRedisTemplate.opsForZSet()
                .score(RedisConstants.BLOG_LIKED_KEY + id, userId.toString());

        if (!(score == null)) {
            // 3.已点赞，取消点赞
            changeLiked(id, userId, -1);
        } else {
            // 4.未点赞，点赞
            changeLiked(id, userId, 1);
        }

        return Result.ok();
    }

    /**
     * 修改笔记点赞数，并同步更新 Redis 中的点赞用户集合
     */
    private void changeLiked(Long blogId, Long userId, int delta) {
        // 先更新 DB 点赞数，成功后再同步 Redis
        boolean isSuccess = update()
                .setSql("liked = liked + " + delta)
                .eq("id", blogId)
                .update();
        if (!isSuccess) {
            return;
        }

        String key = RedisConstants.BLOG_LIKED_KEY + blogId;
        if (delta > 0) {
            // 点赞：把用户加入集合
            stringRedisTemplate.opsForZSet().add(key, userId.toString(), System.currentTimeMillis());
        } else {
            // 取消点赞：把用户移出集合
            stringRedisTemplate.opsForZSet().remove(key, userId.toString());
        }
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













