package com.hmdp.controller;


import com.hmdp.pojo.dto.LoginFormDTO;
import com.hmdp.pojo.dto.PasswordResetDTO;
import com.hmdp.pojo.dto.PasswordUpdateDTO;
import com.hmdp.common.Result;
import com.hmdp.pojo.dto.UserProfileUpdateDTO;
import com.hmdp.service.IUserService;
import com.hmdp.common.constant.AuthConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

@Slf4j
@RestController
@RequestMapping("/user")
@RequiredArgsConstructor
public class UserController {

    private final IUserService userService;


    /**
     * 发送手机验证码
     */
    @PostMapping("code")
    public Result sendCode(@RequestParam("phone") String phone) {
        // 发送短信验证码并保存验证码
        return userService.sendCode(phone);
    }


    /**
     * 登录功能
     */
    @PostMapping("/login")
    public Result login(@RequestBody LoginFormDTO loginForm) {
        // 实现登录功能
        return userService.login(loginForm);
    }


    /**
     * 登出功能
     */
    @PostMapping("/logout")
    public Result logout(@RequestHeader(AuthConstants.TOKEN_HEADER) String token) {
        return userService.logout(token);
    }


    /**
     * 获取当前登录用户的最新资料
     */
    @GetMapping("/me")
    public Result me() {
        return userService.me();
    }


    /**
     * 根据用户 id 查询扩展资料
     */
    @GetMapping("/info/{id}")
    public Result info(@PathVariable("id") Long userId) {
        return userService.info(userId);
    }


    /**
     * 根据用户 id 查询公开资料（昵称、头像），用于他人主页
     */
    @GetMapping("/{id}")
    public Result queryUserById(@PathVariable("id") Long userId) {
        return userService.queryUserById(userId);
    }


    /**
     * 更新当前登录用户的资料
     */
    @PutMapping("/profile")
    public Result updateProfile(@RequestBody UserProfileUpdateDTO dto,
                                @RequestHeader(AuthConstants.TOKEN_HEADER) String token) {
        return userService.updateProfile(dto, token);
    }


    /**
     * 设置或修改当前登录用户的密码
     */
    @PutMapping("/password")
    public Result updatePassword(@RequestBody PasswordUpdateDTO dto) {
        return userService.updatePassword(dto);
    }


    /**
     * 忘记密码：凭短信验证码重置密码（无需登录）
     */
    @PostMapping("/password/reset")
    public Result resetPassword(@RequestBody PasswordResetDTO dto) {
        return userService.resetPassword(dto);
    }


    /**
     * 用户签到
     */
    @PostMapping("/sign")
    public Result sign(){
        return userService.sign();
    }


    /**
     * 统计用户截止当前时间在本月的连续签到天数
     */
    @PostMapping("/sign/count")
    public Result signCount(){
        return userService.signCount();
    }
}


