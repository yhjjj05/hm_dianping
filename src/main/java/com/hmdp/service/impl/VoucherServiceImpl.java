package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.common.Result;
import com.hmdp.pojo.entity.Voucher;
import com.hmdp.mapper.VoucherMapper;
import com.hmdp.pojo.entity.SeckillVoucher;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherService;
import com.hmdp.common.constant.RedisConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
@RequiredArgsConstructor
public class VoucherServiceImpl extends ServiceImpl<VoucherMapper, Voucher> implements IVoucherService {

    /** tb_voucher.type：0 普通券，1 秒杀券 */
    private static final int TYPE_SECKILL = 1;

    private final ISeckillVoucherService seckillVoucherService;

    private final StringRedisTemplate stringRedisTemplate;

    @Override
    public Result queryVoucherOfShop(Long shopId) {
        // 查询优惠券信息
        List<Voucher> vouchers = getBaseMapper().queryVoucherOfShop(shopId);
        // 返回结果
        return Result.ok(vouchers);
    }

    @Override
    @Transactional
    public void addSeckillVoucher(Voucher voucher) {
        LocalDateTime beginTime = voucher.getBeginTime();
        LocalDateTime endTime = voucher.getEndTime();
        Integer stock = voucher.getStock();

        // 入参校验
        if (beginTime == null || endTime == null) {
            throw new IllegalArgumentException("秒杀开始时间和结束时间不能为空");
        }
        if (!beginTime.isBefore(endTime)) {
            throw new IllegalArgumentException("秒杀开始时间必须早于结束时间");
        }
        if (stock == null || stock <= 0) {
            throw new IllegalArgumentException("秒杀库存必须为正数");
        }

        // 类型由服务端强制，不信任客户端入参
        voucher.setType(TYPE_SECKILL);

        // 保存优惠券
        save(voucher);

        // 保存秒杀信息
        SeckillVoucher seckillVoucher = new SeckillVoucher();
        seckillVoucher.setVoucherId(voucher.getId());
        seckillVoucher.setStock(stock);
        seckillVoucher.setBeginTime(beginTime);
        seckillVoucher.setEndTime(endTime);
        seckillVoucherService.save(seckillVoucher);

        // 方法返回之后，事务才真正提交，所以Redis写入延迟到事务提交后，避免DB回滚留下幽灵活动（redis写了，但DB没有）
        Long voucherId = voucher.getId();

        // 判断当前有没有事务
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            // 把回调对象（afterCommit）登记到当前事务上，不会立即执行
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    writeSeckillToRedis(voucherId, stock, beginTime, endTime);
                }
            });
        } else {
            // 同类内部调用没有事务，此时 save 已提交，直接写
            writeSeckillToRedis(voucherId, stock, beginTime, endTime);
        }
    }

    /**
     * 事务提交后写入秒杀库存和时间窗。失败只记日志：
     * DB 已提交无法回滚，活动会 fail-closed 不可用，需要人工补数据。
     */
    private void writeSeckillToRedis(Long voucherId, Integer stock,
                                     LocalDateTime beginTime, LocalDateTime endTime) {
        try {
            // 活动结束后保留 1 天；endTime 已过去时（此时ttl可能为负数）至少保留 1 小时，避免 expire 传非正数直接删 key
            long ttl = Duration.between(LocalDateTime.now(), endTime).getSeconds()
                    + RedisConstants.SECKILL_KEY_BUFFER_SECONDS;
            ttl = Math.max(ttl, RedisConstants.SECKILL_KEY_MIN_TTL_SECONDS);

            // 库存在建券时写入，之后只由 Lua 扣减
            stringRedisTemplate.opsForValue().set(
                    RedisConstants.SECKILL_STOCK_KEY + voucherId, stock.toString(), ttl, TimeUnit.SECONDS);

            // 时间窗存 epoch 秒，Lua 用 Redis 服务端时间比较
            Map<String, String> timeWindow = new HashMap<>();
            timeWindow.put("begin", String.valueOf(beginTime.atZone(ZoneId.systemDefault()).toEpochSecond()));
            timeWindow.put("end", String.valueOf(endTime.atZone(ZoneId.systemDefault()).toEpochSecond()));

            String timeKey = RedisConstants.SECKILL_TIME_KEY + voucherId;
            stringRedisTemplate.opsForHash().putAll(timeKey, timeWindow);

            // Hash 没有原子带过期的写入，只能补一条 expire；失败只会让 key 多驻留
            stringRedisTemplate.expire(timeKey, ttl, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.error("秒杀活动已入库但 Redis 初始化失败，活动将不可用，需人工补数据：voucherId={}", voucherId, e);
        }
    }
}
