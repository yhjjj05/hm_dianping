package com.hmdp.pojo.dto;

import lombok.Data;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Positive;
import javax.validation.constraints.Size;

/**
 * 发表评论的请求体
 * <p>
 * 只暴露客户端可填的字段：userId 由服务端填充；liked/status/createTime 由数据库或服务端维护。
 * 回复时传被回复评论的 id（answerId），楼根 parent_id 由服务端推导，不让客户端指定。
 */
@Data
public class BlogCommentDTO {

    @NotNull(message = "笔记 id 不能为空")
    @Positive(message = "笔记 id 无效")
    private Long blogId;

    @NotBlank(message = "评论内容不能为空")
    @Size(max = 255, message = "评论内容不能超过 255 个字符")
    private String content;

    /**
     * 被回复的评论 id；为空表示发一级评论。
     * 不需要传 parentId：服务端会沿被回复评论找到楼根，一级评论填 0、回复填楼根 id。
     */
    @Positive(message = "回复的评论 id 无效")
    private Long answerId;
}
