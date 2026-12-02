package com.hmdp.service.impl;

import com.hmdp.pojo.entity.ShopType;
import com.hmdp.mapper.ShopTypeMapper;
import com.hmdp.service.IShopTypeService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class ShopTypeServiceImpl extends ServiceImpl<ShopTypeMapper, ShopType> implements IShopTypeService {

    /**
     * 查询全部店铺类型，按 sort 升序排列
     */
    @Override
    public List<ShopType> queryTypeList() {
        return query().orderByAsc("sort").list();
    }
}
