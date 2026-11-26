package com.hmdp.service;

import com.hmdp.common.Result;
import com.hmdp.pojo.entity.Follow;
import com.baomidou.mybatisplus.extension.service.IService;

public interface IFollowService extends IService<Follow> {

    Result follow(Long followeeId, Boolean isFollow);

    Result isFollow(Long followeeId);

    Result followCommons(Long otherUserId);

    Result counts(Long userId);

    Result followers(Long userId);

    Result followees(Long userId);
}
