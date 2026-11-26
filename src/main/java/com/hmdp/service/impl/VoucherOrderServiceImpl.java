package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.common.Result;
import com.hmdp.pojo.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.common.constant.RedisConstants;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.common.UserHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
@Slf4j
@RequiredArgsConstructor
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {


    // 秒杀下单流程：
    // 1. 开启后台消费线程（初始队列为空，take（）阻塞，take（）是从队列头部取一个订单）
    // 2. 再进入seckillVoucher()
    // 3. 获取当前用户
    // 4. 执行 Lua 脚本（用户抢购）
    // 5. 按脚本返回码判断失败原因并返回
    // 6. 生成订单 id，构造订单对象
    //    - 生成失败 → rollback
    // 7. 订单入队，由后台单线程异步落库
    //    - 入队失败 → rollback
    // 8. 入队成功立即返回订单 id，不等待落库
    //
    // 异步落库流程（后台单线程）：
    // 1. take() 阻塞取订单；应用关闭时线程被中断，退出循环
    // 2. 通过代理调用 createVoucherOrder
    // 3. 返回 false（DB 库存不足）或抛异常（事务回滚）
    //    - rollback
    // 4. 单条订单失败只记日志，循环继续，避免整个落库线程停掉
    //
    // - 穿透：不存在/无效的券在 Lua 就返回失败（时间 key 缺失 → 5，库存 key 缺失 → 1），
    // - 击穿：秒杀判据全在 Redis，库存 key 的有效期覆盖整个活动期，不存在“热点 key 过期后并发回源重建”；
    // - 雪崩：key 过期只会让请求 fail-closed 被拒绝，不会产生 DB 回源峰值；


    private final ISeckillVoucherService seckillVoucherService;

    private final RedisIdWorker redisIdWorker;

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 自身代理的延迟引用：后台消费线程是JDK线程池自己创建的，不属于任何一次AOP调用，
     */
    private final ObjectProvider<IVoucherOrderService> selfProvider;

    /**
     * 订单任务队列：抢单主线程只负责入队，落库交给后台线程，缩短请求链路。
     * 有界队列，容量足够大，正常情况下不会满；满了 offer 返回 false 由调用方处理。
     */
    private static final BlockingQueue<VoucherOrder> ORDER_TASKS = new ArrayBlockingQueue<>(1024 * 1024);

    /**
     * 消费订单队列的单线程池：只有 handler 一个常驻任务，单线程保证订单按入队顺序落库。
     */
    private static final ExecutorService SECKILL_ORDER_EXECUTOR = Executors.newSingleThreadExecutor();

    /**
     * SECKILL_SCRIPT 的返回码，Lua 里只能用数字，Java 侧用常量对齐
     * 0 成功；1 库存不足；2 重复下单；3 未开始；4 已结束；5 时间配置缺失
     */
    private static final int SECKILL_RESULT_SUCCESS = 0;
    private static final int SECKILL_RESULT_STOCK_EMPTY = 1;
    private static final int SECKILL_RESULT_DUPLICATE = 2;
    private static final int SECKILL_RESULT_NOT_STARTED = 3;
    private static final int SECKILL_RESULT_ENDED = 4;
    private static final int SECKILL_RESULT_TIME_MISSING = 5;


    /**
     * 秒杀资格校验：时间窗、库存、一人一单判断、扣库存、记录下单用户，
     * 全部在一次脚本执行中原子完成
     * KEYS[1]：库存 key； KEYS[2]：下单用户集合 key； KEYS[3]：时间窗 Hash key
     * ARGV[1]：用户 id； ARGV[2]：key 过期缓冲秒数
     */
    private static final DefaultRedisScript<Long> SECKILL_SCRIPT = new DefaultRedisScript<>(
            // 用 Redis 服务端时间比较，避免多台应用服务器本地时钟不一致
            "local now = tonumber(redis.call('time')[1]); " +
                    // 时间窗以 epoch 秒存在 Hash 里；缺失说明活动没有正确初始化，按不可用处理（fail-closed）
                    "local beginTime = tonumber(redis.call('hget', KEYS[3], 'begin')); " +
                    "local endTime = tonumber(redis.call('hget', KEYS[3], 'end')); " +
                    "if beginTime == nil or endTime == nil then return 5 end; " +
                    "if now < beginTime then return 3 end; " +
                    "if now > endTime then return 4 end; " +

                    // key 不存在时 get 返回 false，tonumber(false) 为 nil，同样按库存不足处理
                    "local stock = tonumber(redis.call('get', KEYS[1])); " +
                    "if stock == nil or stock <= 0 then return 1 end; " +

                    // Set 中已存在该用户，说明已经下过单
                    "if redis.call('sismember', KEYS[2], ARGV[1]) == 1 then return 2 end; " +

                    // 扣减库存并记录下单用户
                    "redis.call('incrby', KEYS[1], -1); " +
                    "redis.call('sadd', KEYS[2], ARGV[1]); " +

                    // 首次 sadd 创建的 Set 没有过期时间；此处一定满足 now <= endTime，
                    // 所以 TTL = 剩余活动时间 + 缓冲，且只设置一次（后续 sadd 不会不断续期）
                    "if redis.call('ttl', KEYS[2]) < 0 then " +
                    "redis.call('expire', KEYS[2], endTime - now + tonumber(ARGV[2])); " +
                    "end; " +
                    "return 0",
            Long.class);


    /**
     * 秒杀失败回补：把 Lua 预占的库存和用户标记原样撤回。
     * 生成订单id失败，生成订单id后入队失败，扣减库存失败(tb_seckill_voucher)，订单落库抛异常(tb_voucher_order)
     * KEYS[1]：库存 key； KEYS[2]：下单用户集合 key
     * ARGV[1]：用户 id
     */
    private static final DefaultRedisScript<Long> SECKILL_ROLLBACK_SCRIPT = new DefaultRedisScript<>(
            // 库存 key 可能已经因活动结束被清理，存在才回加，避免把已删除的活动“复活”
            "if redis.call('exists', KEYS[1]) == 1 then " +
                    "redis.call('incrby', KEYS[1], 1); " +
                    "end; " +
                    "redis.call('srem', KEYS[2], ARGV[1]); " +
                    "return 1",
            Long.class);


    /**
     * 该注解用于标记一个在依赖注入完成后、类正式投入使用之前需要执行的方法，通常用于初始化
     */
    @PostConstruct
    private void init() {
        SECKILL_ORDER_EXECUTOR.submit(new VoucherOrderHandler());
    }

    /**
     * 该注解用于标记Bean在容器销毁前需要执行的方法
     */
    @PreDestroy
    private void destroy() {
        // shutdownNow 会中断阻塞在 take() 上的 handler 线程，让它退出循环
        SECKILL_ORDER_EXECUTOR.shutdownNow();
    }


    /**
     * 后台消费线程：不断从队列取订单并落库。
     * 一条订单处理失败只记日志，不能让 while 循环退出，否则整个秒杀落库就停了。
     */
    private class VoucherOrderHandler implements Runnable {
        @Override
        public void run() {
            // 每次循环开始前检查当前线程有没有被中断
            while (!Thread.currentThread().isInterrupted()) {
                VoucherOrder voucherOrder;
                try {
                    // 队列为空时 take() 阻塞，不占用 CPU
                    voucherOrder = ORDER_TASKS.take();
                } catch (InterruptedException e) {
                    // 应用关闭：恢复中断标记并退出循环
                    Thread.currentThread().interrupt();
                    break;
                }

                try {
                    // 通过代理调用，createVoucherOrder 上的 @Transactional 才会生效
                    boolean success = selfProvider.getObject().createVoucherOrder(voucherOrder);
                    if (!success) {
                        // 数据库判定库存不足，订单不会落库，预占的名额要还回去
                        rollbackSeckill(voucherOrder.getVoucherId(), voucherOrder.getUserId());
                    }
                } catch (Exception e) {
                    // 落库抛异常：事务已回滚，Redis 预占同样要回补
                    log.error("处理订单异常，orderId：{}", voucherOrder.getId(), e);
                    rollbackSeckill(voucherOrder.getVoucherId(), voucherOrder.getUserId());
                }
            }
        }
    }


    @Override
    public Result seckillVoucher(Long voucherId) {
        // 1.获取当前用户
        Long userId = UserHolder.getUser().getId();

        // 2.执行 Lua 脚本：时间窗、库存、一人一单校验与扣库存一步完成
        Long result = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Arrays.asList(RedisConstants.SECKILL_STOCK_KEY + voucherId,
                        RedisConstants.SECKILL_ORDER_KEY + voucherId,
                        RedisConstants.SECKILL_TIME_KEY + voucherId),
                userId.toString(),
                String.valueOf(RedisConstants.SECKILL_KEY_BUFFER_SECONDS));

        // 3.根据脚本返回值判断是否抢购成功
        int code = result.intValue();
        switch (code) {
            case SECKILL_RESULT_SUCCESS:
                break;
            case SECKILL_RESULT_STOCK_EMPTY:
                return Result.fail("库存不足");
            case SECKILL_RESULT_DUPLICATE:
                return Result.fail("不能重复下单");
            case SECKILL_RESULT_NOT_STARTED:
                return Result.fail("秒杀尚未开始");
            case SECKILL_RESULT_ENDED:
                return Result.fail("秒杀已结束");
            case SECKILL_RESULT_TIME_MISSING:
            default:
                return Result.fail("秒杀活动不存在");
        }

        // 4.生成订单 id，构造订单对象
        long orderId;
        try {
            orderId = redisIdWorker.nextId("order");
        } catch (Exception e) {
            // 生成 id 也要访问 Redis，失败时 Lua 已经预占，必须回补
            log.error("生成订单 id 失败，userId：{}，voucherId：{}", userId, voucherId, e);
            rollbackSeckill(voucherId, userId);
            return Result.fail("系统繁忙，请稍后重试");
        }

        VoucherOrder voucherOrder = new VoucherOrder();
        voucherOrder.setId(orderId);
        voucherOrder.setUserId(userId);
        voucherOrder.setVoucherId(voucherId);

        // 5.订单入队，由后台线程异步落库
        if (!ORDER_TASKS.offer(voucherOrder)) {
            log.error("订单队列已满，orderId：{}，userId：{}，voucherId：{}", orderId, userId, voucherId);
            rollbackSeckill(voucherId, userId);
            return Result.fail("系统繁忙，请稍后重试");
        }

        return Result.ok(orderId);
    }


    /**
     * 异步落库：订单已在 Redis 侧校验并扣减过，这里只负责写 MySQL。
     * 一人一单已由 Lua 的 sismember 保证，无需再加分布式锁。
     * 由后台线程通过代理调用，事务才生效。
     */
    @Override
    @Transactional
    public boolean createVoucherOrder(VoucherOrder voucherOrder) {
        Long userId = voucherOrder.getUserId();
        Long voucherId = voucherOrder.getVoucherId();

        // 1.扣减数据库库存（乐观锁：只有库存大于 0 才更新，避免与 Redis 状态不一致时扣成负数）
        boolean success = seckillVoucherService.update()
                .setSql("stock = stock - 1")
                .eq("voucher_id", voucherId)
                .gt("stock", 0)
                .update();

        if (!success) {
            log.error("数据库库存不足，voucherId：{}，userId：{}", voucherId, userId);
            // 这里没改过数据库，返回 false 后事务正常提交；由调用方负责回补 Redis
            return false;
        }

        // 2.订单落库（id 已在抢单主线程生成好）
        // save 返回 false 说明一行都没写进去，必须抛异常触发回滚，否则会出现“库存扣了、订单没落库”
        if (!save(voucherOrder)) {
            throw new IllegalStateException("订单保存失败，orderId：" + voucherOrder.getId());
        }
        return true;
    }

    /**
     * 回补 Redis 预占：库存 +1，并把用户从已下单集合中移除。
     * 补偿本身失败（Redis 不可用）只记日志，留给后续对账/人工处理。
     */
    private void rollbackSeckill(Long voucherId, Long userId) {
        try {
            stringRedisTemplate.execute(
                    SECKILL_ROLLBACK_SCRIPT,
                    Arrays.asList(RedisConstants.SECKILL_STOCK_KEY + voucherId,
                            RedisConstants.SECKILL_ORDER_KEY + voucherId),
                    userId.toString());
            log.warn("秒杀订单处理失败，已回补 Redis 预占：voucherId={}，userId={}", voucherId, userId);
        } catch (Exception e) {
            log.error("秒杀预占回补失败，需要人工处理：voucherId={}，userId={}", voucherId, userId, e);
        }
    }
}
