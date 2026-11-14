package com.hmdp.service.impl;

import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.service.IShopService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.RedisData;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {

    private final StringRedisTemplate stringRedisTemplate;


    @Override
    public Result queryById(Long id) {
        // 逻辑过期（防击穿）+ 写“”（防穿透）
        Shop shop = queryWithLogicalExpire(id);
        if (shop == null) {
            return Result.fail("店铺不存在");
        }

        return Result.ok(shop);
    }

    private static final ExecutorService CACHE_REBUILD_EXECUTOR = Executors.newFixedThreadPool(10);

    // 逻辑过期解决缓存击穿
    public Shop queryWithLogicalExpire(Long id) {
        // 1.从redis查询店铺缓存
        String shopJson = stringRedisTemplate.opsForValue().get(RedisConstants.CACHE_SHOP_KEY + id);

        // 2.判断缓存是否命中
        if (StrUtil.isBlank(shopJson)) {
            // 3.未命中（冷 key / 空值哨兵 / 被 update 删掉），统一回源
            return queryWithPassThrough(id);
        }

        // 读取：JSON → 包装(data)
        // 4.命中，把JSON反序列化为对象
        RedisData redisData = JSONUtil.toBean(shopJson, RedisData.class);
        LocalDateTime expireTime = redisData.getExpireTime();

        // 4.1.兼容旧格式（裸 Shop JSON），避免 expireTime 为 null 时 NPE
        if (expireTime == null) {
            stringRedisTemplate.delete(RedisConstants.CACHE_SHOP_KEY + id);
            return queryWithPassThrough(id);
        }

        // 读取：包装(data) → Shop
        Shop shop = JSONUtil.toBean((JSONObject) redisData.getData(), Shop.class);

        // 5.判断是否过期
        if (expireTime.isAfter(LocalDateTime.now())) {
            // 5.1.未过期，返回店铺信息
            return shop;
        }

        // 5.2.已过期，需要缓存重建
        // 6.1.获取互斥锁
        boolean isLock = tryLock(RedisConstants.LOCK_SHOP_KEY + id);

        // 6.2.判断获取是否成功
        if (isLock) {
            // 6.3.成功，开启独立线程，实现缓存重建
            CACHE_REBUILD_EXECUTOR.submit(() -> {
                try {
                    this.saveShop2Redis(id);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    unlock(RedisConstants.LOCK_SHOP_KEY + id);
                }
            });
        }

        return shop;
    }

    // 解决缓存穿透（空值写到redis）
    public Shop queryWithPassThrough(Long id) {
        // 1.从redis查询店铺缓存
        String shopJson = stringRedisTemplate.opsForValue().get(RedisConstants.CACHE_SHOP_KEY + id);

        // 2.判断是否是非空白字符串
        if (StrUtil.isNotBlank(shopJson)) {
            // 3.是，解包后返回（缓存统一存 RedisData 包装）
            RedisData redisData = JSONUtil.toBean(shopJson, RedisData.class);

            // 同queryWithLogicalExpire里4.1
            if (redisData.getExpireTime() != null) {
                return JSONUtil.toBean((JSONObject) redisData.getData(), Shop.class);
            }

            stringRedisTemplate.delete(RedisConstants.CACHE_SHOP_KEY + id);
        } else if (shopJson != null) {
            // 空值哨兵：数据库里也没有，直接返回
            return null;
        }

        // 4.根据id查询数据库
        Shop shop = getById(id);

        // 5.数据库里不存在则将空值写入redis
        if (shop == null) {
            stringRedisTemplate.opsForValue().set(RedisConstants.CACHE_SHOP_KEY + id, "",
                    RedisConstants.CACHE_NULL_TTL, TimeUnit.MINUTES);

            return null;
        }

        // 6.存在则将店铺数据写入redis（统一包装格式）
        saveShop2Redis(id, shop);

        return shop;
    }

    // 获取互斥锁
    private boolean tryLock(String key) {
        Boolean flag = stringRedisTemplate.opsForValue().setIfAbsent(key, "1", RedisConstants.LOCK_SHOP_TTL, TimeUnit.SECONDS);

        return BooleanUtil.isTrue(flag);
    }

    private void unlock(String key) {
        stringRedisTemplate.delete(key);
    }

    private void saveShop2Redis(Long id) {
        // 1.查询店铺数据
        Shop shop = getById(id);
        saveShop2Redis(id, shop);
    }

    private void saveShop2Redis(Long id, Shop shop) {
        // 2.封装逻辑过期时间
        RedisData redisData = new RedisData();

        // 3.写入：Shop → 包装(data) → JSON
        redisData.setData(shop);
        redisData.setExpireTime(LocalDateTime.now().plusSeconds(RedisConstants.CACHE_SHOP_LOGICAL_TTL_SECONDS));

        stringRedisTemplate.opsForValue().set(RedisConstants.CACHE_SHOP_KEY + id, JSONUtil.toJsonStr(redisData));
    }


    @Override
    @Transactional
    public Result update(Shop shop) {
        Long id = shop.getId();
        if (id == null) {
            return Result.fail("店铺id不能为空");
        }

        /*
         先改数据库再删缓存，尽可能避免并发问题（因为进程1从查库（此时缓存恰好失效）到写缓存是微秒级，有进程2更新数据库并删缓存的可能性小）
         若先删缓存再更新数据库，数据库写操作比缓存写操作慢，进程1删缓存后，容易出现进程2查库再写缓存的情况
         */
        // 1.更新数据库
        updateById(shop);

        // 2.删缓存
        stringRedisTemplate.delete(RedisConstants.CACHE_SHOP_KEY + shop.getId());

        return Result.ok();
    }

}
