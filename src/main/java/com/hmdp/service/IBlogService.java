package com.hmdp.service;

import com.hmdp.dto.BlogSubmitDTO;
import com.hmdp.dto.Result;
import com.hmdp.entity.Blog;
import com.baomidou.mybatisplus.extension.service.IService;

public interface IBlogService extends IService<Blog> {

    Result saveBlog(BlogSubmitDTO blogDTO);

    Result deleteBlog(Long id);

    Result queryMyBlog(Integer current);

    Result queryBlogByUserId(Long userId, Integer current);

    Result queryHotBlog(Integer current);

    Result queryBlogById(Long id);

    Result likeBlog(Long id);

    Result queryBlogLikesTop5(Long id);
}
