package com.hmdp.service;

import com.hmdp.common.Result;
import com.hmdp.pojo.entity.Shop;
import com.baomidou.mybatisplus.extension.service.IService;


public interface IShopService extends IService<Shop> {

    Result queryShopById(Long id);

    Result saveShop(Shop shop);

    Result update(Shop shop);

    Result queryShopByType(Integer typeId, Integer current, Double x, Double y, String sortBy, String order);

    Result queryShopByName(String name, Integer current);
}
