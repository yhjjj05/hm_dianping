package com.hmdp.controller;

import com.hmdp.common.Result;
import com.hmdp.pojo.dto.BlogCommentDTO;
import com.hmdp.service.IBlogCommentsService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.validation.Valid;

@RestController
@RequestMapping("/blog-comments")
@RequiredArgsConstructor
public class BlogCommentsController {

    private final IBlogCommentsService blogCommentsService;


    /**
     * 发表评论，返回评论 id
     */
    @PostMapping
    public Result saveComment(@Valid @RequestBody BlogCommentDTO dto) {
        return blogCommentsService.saveComment(dto);
    }


    /**
     * 分页查询某条笔记的评论
     */
    @GetMapping("/of/blog/{blogId}")
    public Result queryCommentsByBlog(@PathVariable("blogId") Long blogId,
                                      @RequestParam(value = "current", defaultValue = "1") Integer current) {
        return blogCommentsService.queryCommentsByBlog(blogId, current);
    }


    /**
     * 分页查询某条一级评论下的回复（楼中楼）
     */
    @GetMapping("/{id}/replies")
    public Result queryReplies(@PathVariable("id") Long id,
                               @RequestParam(value = "current", defaultValue = "1") Integer current) {
        return blogCommentsService.queryReplies(id, current);
    }


    /**
     * 分页查询我收到的消息：我笔记下的评论 + 别人对我评论的回复
     */
    @GetMapping("/received")
    public Result queryReceivedMessages(@RequestParam(value = "current", defaultValue = "1") Integer current) {
        return blogCommentsService.queryReceivedMessages(current);
    }


    /**
     * 查询我发布的笔记收到的未读评论数（消息红点用）
     */
    @GetMapping("/unread-count")
    public Result queryUnreadCount() {
        return blogCommentsService.queryUnreadCount();
    }


    /**
     * 把我收到的评论全部标记为已读
     */
    @PostMapping("/read")
    public Result markAllReceivedRead() {
        return blogCommentsService.markAllReceivedRead();
    }


    /**
     * 点赞 / 取消点赞评论
     */
    @PutMapping("/like/{id}")
    public Result likeComment(@PathVariable("id") Long id) {
        return blogCommentsService.likeComment(id);
    }


    /**
     * 删除评论（只能删自己的）
     */
    @DeleteMapping("/{id}")
    public Result deleteComment(@PathVariable("id") Long id) {
        return blogCommentsService.deleteComment(id);
    }


    /**
     * 设置评论可见性（只有笔记作者可以操作）
     */
    @PutMapping("/{id}/visible/{visible}")
    public Result setCommentVisible(@PathVariable("id") Long id,
                                    @PathVariable("visible") Boolean visible) {
        return blogCommentsService.setCommentVisible(id, visible);
    }
}
