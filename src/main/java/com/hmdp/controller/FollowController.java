package com.hmdp.controller;

import com.hmdp.common.Result;
import com.hmdp.service.IFollowService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/follow")
@RequiredArgsConstructor
public class FollowController {

    private final IFollowService followService;


    /**
     * 关注/取关指定用户
     */
    @PutMapping("/{id}/{isFollow}")
    public Result follow(@PathVariable("id") Long followeeId,
                         @PathVariable("isFollow") Boolean isFollow) {
        return followService.follow(followeeId, isFollow);
    }


    /**
     * 查询当前登录用户是否关注了指定用户
     */
    @GetMapping("/or/not/{id}")
    public Result isFollow(@PathVariable("id") Long followeeId) {
        return followService.isFollow(followeeId);
    }


    /**
     * 查询当前登录用户与指定用户的共同关注
     */
    @GetMapping("/common/{id}")
    public Result followCommons(@PathVariable("id") Long otherUserId){
        return followService.followCommons(otherUserId);
    }


    /**
     * 查询指定用户的粉丝数和关注数
     */
    @GetMapping("/counts/{id}")
    public Result followCounts(@PathVariable("id") Long userId) {
        return followService.counts(userId);
    }


    /**
     * 查询指定用户的粉丝列表（最近关注的在前）
     */
    @GetMapping("/followers/{id}")
    public Result followers(@PathVariable("id") Long userId) {
        return followService.followers(userId);
    }


    /**
     * 查询指定用户的关注列表（最近关注的在前）
     */
    @GetMapping("/followees/{id}")
    public Result followees(@PathVariable("id") Long userId) {
        return followService.followees(userId);
    }
}
