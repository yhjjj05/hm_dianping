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
     * 分页查询某条一级评论下的回复（时间正序，只返回正常状态）
     */
    Result queryReplies(Long parentId, Integer current);

    /**
     * 分页查询我收到的消息：我笔记下的评论 + 别人对我评论的回复（不含自己发的，最新在前）
     */
    Result queryReceivedMessages(Integer current);

    /**
     * 统计我收到的未读消息数（消息红点用）
     */
    Result queryUnreadCount();

    /**
     * 把我收到的消息全部标记为已读
     */
    Result markAllReceivedRead();

    /**
     * 删除评论：只能删自己的，同时把笔记评论数 -1
     */
    Result deleteComment(Long id);

    /**
     * 点赞 / 取消点赞评论（同一接口切换）
     */
    Result likeComment(Long id);

    /**
     * 设置评论可见性：只有笔记作者可以隐藏/恢复自己笔记下的评论
     */
    Result setCommentVisible(Long id, Boolean visible);
}
