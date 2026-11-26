package com.hmdp.service;

import com.hmdp.common.Result;
import com.hmdp.pojo.entity.VoucherOrder;
import com.baomidou.mybatisplus.extension.service.IService;

public interface IVoucherOrderService extends IService<VoucherOrder> {

    Result seckillVoucher(Long voucherId);

    /**
     * 异步落库。
     *
     * @return true 落库成功；false 数据库库存不足（调用方需要回补 Redis 预占）
     */
    boolean createVoucherOrder(VoucherOrder voucherOrder);
}
