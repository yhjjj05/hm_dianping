package com.hmdp.pojo.dto;

import lombok.Data;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Positive;
import javax.validation.constraints.Size;

/**
 * 发表评论的请求体
 * <p>
 * 只暴露客户端可填的字段：userId 由服务端填充，parentId/answerId 本期固定为 0（不做回复），
 * liked/status/createTime 由数据库或服务端维护。
 */
@Data
public class BlogCommentDTO {

    @NotNull(message = "笔记 id 不能为空")
    @Positive(message = "笔记 id 无效")
    private Long blogId;

    @NotBlank(message = "评论内容不能为空")
    @Size(max = 255, message = "评论内容不能超过 255 个字符")
    private String content;
}
