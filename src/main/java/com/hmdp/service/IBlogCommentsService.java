package com.hmdp.service;

import com.hmdp.common.Result;
import com.hmdp.pojo.dto.BlogCommentDTO;
import com.hmdp.pojo.entity.BlogComments;
import com.baomidou.mybatisplus.extension.service.IService;

public interface IBlogCommentsService extends IService<BlogComments> {

    /**
     * 发表评论：评论写入 tb_blog_comments，同时原子自增 tb_blog.comments
     */
    Result saveComment(BlogCommentDTO dto);

    /**
     * 分页查询某条笔记的评论（最新在前，只返回正常状态）
     */
    Result queryCommentsByBlog(Long blogId, Integer current);

    /**
     * 分页查询我发布的笔记收到的评论（不含自己发的，最新在前）
     */
    Result queryReceivedComments(Integer current);
}
