package com.hmdp.pojo.dto;

import lombok.Data;

/**
 * 通过短信验证码重置密码的请求参数
 */
@Data
public class PasswordResetDTO {

    /**
     * 手机号
     */
    private String phone;

    /**
     * 短信验证码
     */
    private String code;

    /**
     * 新密码
     */
    private String newPassword;
}
