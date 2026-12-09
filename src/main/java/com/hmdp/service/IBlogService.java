package com.hmdp.service;

import com.hmdp.pojo.dto.BlogSubmitDTO;
import com.hmdp.common.Result;
import com.hmdp.pojo.entity.Blog;
import com.baomidou.mybatisplus.extension.service.IService;

public interface IBlogService extends IService<Blog> {

    Result saveBlog(BlogSubmitDTO blogDTO);

    Result deleteBlog(Long id);

    Result queryMyBlog(Integer current);

    Result queryBlogByUserId(Long userId, Integer current);

    Result queryBlogByShopId(Long shopId, Integer current);

    Result queryHotBlog(Integer current);

    Result searchBlog(String keyword, Integer current);

    Result queryBlogById(Long id);

    Result likeBlog(Long id);

    Result queryBlogLikesTop5(Long id);

    Result queryBlogOfFollow(Long max, Integer offset);
}
