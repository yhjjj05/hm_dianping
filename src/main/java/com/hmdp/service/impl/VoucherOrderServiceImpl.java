package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.UserHolder;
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

    private final ISeckillVoucherService seckillVoucherService;

    private final RedisIdWorker redisIdWorker;

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 自身代理的延迟引用：后台消费线程是JDK线程池自己创建的，不属于任何一次AOP调用，
     * 所以用ObjectProvider在真正落库时从容器取代理。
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
     * 秒杀资格校验的 Lua 脚本：库存判断、一人一单判断、扣库存、记录下单用户，
     * 四步在一次脚本执行中原子完成，中间不会插入其他客户端的命令。
     * KEYS[1]：库存 key；KEYS[2]：下单用户集合 key
     * ARGV[1]：用户 id
     * 返回值：0 秒杀成功；1 库存不足；2 重复下单
     */
    private static final DefaultRedisScript<Long> SECKILL_SCRIPT = new DefaultRedisScript<>(
            // key 不存在时 get 返回 false，tonumber(false) 为 nil，同样按库存不足处理
            "local stock = tonumber(redis.call('get', KEYS[1])); " +
                    "if stock == nil or stock <= 0 then return 1 end; " +
                    // Set 中已存在该用户，说明已经下过单
                    "if redis.call('sismember', KEYS[2], ARGV[1]) == 1 then return 2 end; " +
                    // 扣减库存并记录下单用户
                    "redis.call('incrby', KEYS[1], -1); " +
                    "redis.call('sadd', KEYS[2], ARGV[1]); " +
                    "return 0",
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
                try {
                    // 队列为空时 take() 阻塞，不占用 CPU
                    VoucherOrder voucherOrder = ORDER_TASKS.take();

                    // 通过代理调用，createVoucherOrder 上的 @Transactional 才会生效
                    selfProvider.getObject().createVoucherOrder(voucherOrder);
                } catch (InterruptedException e) {
                    // 应用关闭：恢复中断标记并退出循环
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    log.error("处理订单异常", e);
                }
            }
        }
    }


    @Override
    public Result seckillVoucher(Long voucherId) {
        // 1.获取当前用户
        Long userId = UserHolder.getUser().getId();

        // 2.执行 Lua 脚本：库存校验、一人一单校验、扣库存、记录用户一步完成
        Long result = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Arrays.asList(RedisConstants.SECKILL_STOCK_KEY + voucherId,
                        RedisConstants.SECKILL_ORDER_KEY + voucherId),
                userId.toString());

        // 3.根据脚本返回值判断是否抢购成功
        int code = result.intValue();
        if (code != 0) {
            return Result.fail(code == 1 ? "库存不足" : "不能重复下单");
        }

        // 4.生成订单 id，构造订单对象
        long orderId = redisIdWorker.nextId("order");
        VoucherOrder voucherOrder = new VoucherOrder();
        voucherOrder.setId(orderId);
        voucherOrder.setUserId(userId);
        voucherOrder.setVoucherId(voucherId);

        // 5.订单入队，由后台线程异步落库
        if (!ORDER_TASKS.offer(voucherOrder)) {
            log.error("订单队列已满，orderId：{}，userId：{}，voucherId：{}", orderId, userId, voucherId);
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
    public void createVoucherOrder(VoucherOrder voucherOrder) {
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
            return;
        }

        // 2.订单落库（id 已在抢单主线程生成好）
        save(voucherOrder);
    }
}
