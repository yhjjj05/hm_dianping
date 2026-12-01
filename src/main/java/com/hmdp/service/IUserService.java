package com.hmdp.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.hmdp.pojo.dto.LoginFormDTO;
import com.hmdp.pojo.dto.PasswordResetDTO;
import com.hmdp.pojo.dto.PasswordUpdateDTO;
import com.hmdp.common.Result;
import com.hmdp.pojo.dto.UserProfileUpdateDTO;
import com.hmdp.pojo.entity.User;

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


    /**
     * 获取当前登录用户的最新资料
     */
    Result me();


    /**
     * 根据用户 id 查询公开资料（昵称、头像），不含手机号和密码
     */
    Result queryUserById(Long userId);


    /**
     * 根据用户 id 查询扩展资料
     */
    Result info(Long userId);


    /**
     * 更新当前用户资料，只更新非 null 的字段
     */
    Result updateProfile(UserProfileUpdateDTO dto, String token);


    /**
     * 设置或修改当前用户的登录密码
     */
    Result updatePassword(PasswordUpdateDTO dto);


    /**
     * 忘记密码：凭短信验证码重置密码
     */
    Result resetPassword(PasswordResetDTO dto);

    Result sign();

    Result signCount();
}


























