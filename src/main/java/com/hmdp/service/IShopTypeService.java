package com.hmdp.service;

import com.hmdp.pojo.entity.ShopType;
import com.baomidou.mybatisplus.extension.service.IService;

import java.util.List;

public interface IShopTypeService extends IService<ShopType> {

    /**
     * 查询全部店铺类型，按 sort 升序排列
     */
    List<ShopType> queryTypeList();
}
