package com.hmdp.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_blog_comments")
public class BlogComments implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 主键
     */
    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /**
     * 用户id
     */
    private Long userId;

    /**
     * 探店id
     */
    private Long blogId;

    /**
     * 关联的1级评论id，如果是一级评论，则值为0
     */
    private Long parentId;

    /**
     * 回复的评论id
     */
    private Long answerId;

    /**
     * 被回复评论的作者
     */
    private Long replyUserId;

    /**
     * 回复的内容
     */
    private String content;

    /**
     * 点赞数
     */
    private Integer liked;

    /**
     * 状态，0：正常，1：禁止查看
     */
    private Boolean status;

    /**
     * 评论人昵称（非表字段，查询时批量填充）
     */
    @TableField(exist = false)
    private String nickName;

    /**
     * 评论人头像（非表字段，查询时批量填充）
     */
    @TableField(exist = false)
    private String icon;

    /**
     * 来源笔记标题（非表字段，仅"收到的评论"场景填充）
     */
    @TableField(exist = false)
    private String blogTitle;

    /**
     * 当前登录用户是否已点赞该评论（非表字段，查询时填充）
     */
    @TableField(exist = false)
    private Boolean isLike;

    /**
     * 该评论下的回复数（非表字段，查一级评论列表时填充）
     */
    @TableField(exist = false)
    private Integer replyCount;

    /**
     * 被回复人的昵称（非表字段，查回复列表时填充，前端展示"回复 @xxx"）
     */
    @TableField(exist = false)
    private String replyToNickName;

    /**
     * 是否在回复我
     */
    @TableField(exist = false)
    private Boolean replyToMe;

    /**
     * 创建时间
     */
    private LocalDateTime createTime;

    /**
     * 更新时间
     */
    private LocalDateTime updateTime;


}
