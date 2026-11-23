package com.hmdp.controller;


import com.hmdp.dto.LoginFormDTO;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserProfileUpdateDTO;
import com.hmdp.service.IUserService;
import com.hmdp.utils.AuthConstants;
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
     *
     * @param loginForm 登录参数，包含手机号、验证码；或者手机号、密码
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
     * 更新当前登录用户的资料
     */
    @PutMapping("/profile")
    public Result updateProfile(@RequestBody UserProfileUpdateDTO dto,
                                @RequestHeader(AuthConstants.TOKEN_HEADER) String token) {
        return userService.updateProfile(dto, token);
    }
}






















