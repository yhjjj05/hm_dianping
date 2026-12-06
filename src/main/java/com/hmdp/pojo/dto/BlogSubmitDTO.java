package com.hmdp.pojo.dto;

import lombok.Data;

import javax.validation.constraints.Max;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotEmpty;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Positive;
import javax.validation.constraints.Size;
import java.util.List;

/**
 * 发布探店笔记的请求体
 * <p>
 * 只暴露客户端可填的字段：userId 由服务端填充，liked/comments/createTime 由数据库维护。
 * 字段格式校验由注解完成，店铺是否存在的查库规则留在 Service。
 */
@Data
public class BlogSubmitDTO {

    @NotBlank(message = "标题不能为空")
    @Size(max = 255, message = "标题不能超过 255 个字符")
    private String title;

    @NotBlank(message = "内容不能为空")
    @Size(max = 2048, message = "内容不能超过 2048 个字符")
    private String content;

    @NotEmpty(message = "请至少上传一张图片")
    @Size(max = 9, message = "最多上传 9 张图片")
    private List<@NotBlank(message = "图片信息无效") String> images;

    /**
     * 店铺评分，按星级乘 10 提交：10=1星，15=1.5星，…，50=5星
     */
    @NotNull(message = "请选择店铺评分")
    @Min(value = 10, message = "评分范围为 1~5 星")
    @Max(value = 50, message = "评分范围为 1~5 星")
    private Integer rating;

    @NotNull(message = "店铺信息无效")
    @Positive(message = "店铺信息无效")
    private Long shopId;
}
