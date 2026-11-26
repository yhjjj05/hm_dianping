package com.hmdp.pojo.dto;

import lombok.Data;

/**
 * 设置/修改登录密码的请求参数
 */
@Data
public class PasswordUpdateDTO {

    /**
     * 原密码，未设置过密码时可为空
     */
    private String oldPassword;

    /**
     * 新密码
     */
    private String newPassword;
}
