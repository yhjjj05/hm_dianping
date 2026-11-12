package com.hmdp.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.hmdp.dto.LoginFormDTO;
import com.hmdp.dto.Result;
import com.hmdp.entity.User;

public interface IUserService extends IService<User> {

    /**
     * 发送手机验证码
     */
    Result sendCode(String phone);


    /**
     * 登录功能
     *
     * @param loginForm 登录参数，包含手机号、验证码；或者手机号、密码
     */
    Result login(LoginFormDTO loginForm);


    /**
     * 登出功能
     *
     * @param token 当前登录令牌
     */
    Result logout(String token);
}


























