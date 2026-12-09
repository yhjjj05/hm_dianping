package com.hmdp.controller;


import com.hmdp.pojo.dto.BlogSubmitDTO;
import com.hmdp.common.Result;
import com.hmdp.service.IBlogService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import javax.validation.Valid;

@RestController
@RequestMapping("/blog")
@RequiredArgsConstructor
public class BlogController {

    private final IBlogService blogService;


    /**
     * 发布探店笔记，返回笔记 id
     */
    @PostMapping
    public Result saveBlog(@Valid @RequestBody BlogSubmitDTO blogDTO) {
        return blogService.saveBlog(blogDTO);
    }


    /**
     * 删除笔记（只能删除自己的）
     */
    @DeleteMapping("/{id}")
    public Result deleteBlog(@PathVariable("id") Long id) {
        return blogService.deleteBlog(id);
    }


    /**
     * 分页查询当前登录用户的笔记
     */
    @GetMapping("/of/me")
    public Result queryMyBlog(@RequestParam(value = "current", defaultValue = "1") Integer current) {
        return blogService.queryMyBlog(current);
    }


    /**
     * 分页查询热门笔记（按点赞数倒序），并填充作者昵称和头像
     */
    @GetMapping("/hot")
    public Result queryHotBlog(@RequestParam(value = "current", defaultValue = "1") Integer current) {
        return blogService.queryHotBlog(current);
    }


    /**
     * 根据关键字分页搜索笔记：标题或内容包含关键字，按发布时间倒序
     */
    @GetMapping("/search")
    public Result searchBlog(@RequestParam(value = "keyword", required = false) String keyword,
                             @RequestParam(value = "current", defaultValue = "1") Integer current) {
        return blogService.searchBlog(keyword, current);
    }


    /**
     * 根据 id 查询笔记详情，不存在则返回失败，并填充作者昵称和头像
     */
    @GetMapping("/{id}")
    public Result queryBlogById(@PathVariable("id") Long id) {
        return blogService.queryBlogById(id);
    }


    /**
     * 点赞笔记
     */
    @PutMapping("/like/{id}")
    public Result likeBlog(@PathVariable("id") Long id) {
        return blogService.likeBlog(id);
    }


    /**
     * 查询最近点赞的 Top5 用户
     */
    @GetMapping("/likes/{id}")
    public Result queryBlogLikesTop5(@PathVariable("id") Long id) {
        return blogService.queryBlogLikesTop5(id);
    }


    /**
     * 分页查询指定用户的笔记（他人主页）
     */
    @GetMapping("/of/user")
    public Result queryBlogByUserId(@RequestParam("id") Long userId,
                                    @RequestParam(value = "current", defaultValue = "1") Integer current) {
        return blogService.queryBlogByUserId(userId, current);
    }


    /**
     * 滚动分页查询当前用户关注的笔记（Feed 流），按发布时间倒序返回
     */
    @GetMapping("/of/follow")
    public Result queryBlogOfFollow(@RequestParam("lastId") Long max,
                                    @RequestParam(value = "offset", defaultValue = "0") Integer offset) {
        return blogService.queryBlogOfFollow(max, offset);
    }


    /**
     * 分页查询指定店铺的笔记（店铺评价），按发布时间倒序
     */
    @GetMapping("/of/shop")
    public Result queryBlogByShopId(@RequestParam("shopId") Long shopId,
                                    @RequestParam(value = "current", defaultValue = "1") Integer current) {
        return blogService.queryBlogByShopId(shopId, current);
    }

}










