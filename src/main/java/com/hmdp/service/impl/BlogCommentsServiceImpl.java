package com.hmdp.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.common.Result;
import com.hmdp.common.UserHolder;
import com.hmdp.common.constant.SystemConstants;
import com.hmdp.mapper.BlogCommentsMapper;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.pojo.dto.BlogCommentDTO;
import com.hmdp.pojo.entity.Blog;
import com.hmdp.pojo.entity.BlogComments;
import com.hmdp.pojo.entity.User;
import com.hmdp.pojo.result.PageResult;
import com.hmdp.service.IBlogCommentsService;
import com.hmdp.service.IUserService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class BlogCommentsServiceImpl extends ServiceImpl<BlogCommentsMapper, BlogComments> implements IBlogCommentsService {


    // 评论功能：
    // 1. 发表评论：校验笔记存在 → 插入一级评论 → 同一事务内原子自增 tb_blog.comments
    // 2. 笔记评论列表：按 blog_id + 正常状态分页查，批量补评论人昵称/头像
    // 3. 收到的评论：先查我发布的笔记，再查这些笔记下别人发的评论，
    //    批量补评论人信息和来源笔记标题


    /**
     * 直接注入 BlogMapper，BlogServiceImpl 已经依赖 IBlogCommentsService（删除笔记时级联删评论），
     * 再反向依赖会形成循环依赖，用 Mapper 只做「查笔记 + 改计数」两件事，最省事
     */
    private final BlogMapper blogMapper;

    private final IUserService userService;

    /**
     * 评论人已被注销时的展示信息
     */
    private static final String DEFAULT_AUTHOR_NAME = "用户已注销";
    private static final String DEFAULT_AUTHOR_ICON = "/imgs/icons/default-icon.png";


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

        Page<BlogComments> page = query()
                .eq("blog_id", blogId)
                .eq("status", 0)
                .orderByDesc("create_time")
                .orderByDesc("id")
                .page(new Page<>(normalizeCurrent(current), SystemConstants.MAX_PAGE_SIZE));

        List<BlogComments> records = page.getRecords();
        fillCommentUserBatch(records, null);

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
}
