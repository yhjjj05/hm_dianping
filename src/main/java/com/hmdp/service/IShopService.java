package com.hmdp.service;

import com.hmdp.common.Result;
import com.hmdp.pojo.entity.Shop;
import com.baomidou.mybatisplus.extension.service.IService;


public interface IShopService extends IService<Shop> {

    Result queryById(Long id);

    Result update(Shop shop);
}
