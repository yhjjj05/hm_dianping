package com.hmdp.service.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.extension.conditions.query.QueryChainWrapper;
import com.hmdp.common.Result;
import com.hmdp.pojo.result.PageResult;
import com.hmdp.pojo.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.service.IShopService;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.common.constant.RedisConstants;
import com.hmdp.common.constant.SystemConstants;
import com.hmdp.utils.RedisData;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {


    // 根据 id 查询店铺：
    // 1. 先查 Redis
    // 1.1 未命中（null / "" 哨兵）→ 回源 queryFromDbAndWriteCache
    //     - 回源前再读一次 Redis 做双重检查；命中就返回，读到 "" 直接返回 null
    //     - 库里不存在 → 写 "" 哨兵（短 TTL，防穿透）
    //     - 存在 → 写 RedisData 包装（逻辑过期时间 + 随机物理 TTL）
    // 1.2 命中 → 解析 RedisData 包装；没有 expireTime 说明是旧格式，删 key 回源
    // 2. 判断逻辑过期时间
    // 2.1 未过期 → 直接返回
    // 2.2 已过期 → 抢互斥锁（带 token）
    //     - 抢不到 → 别的线程正在重建，直接返回旧数据
    //     - 抢到 → 提交线程池异步重建，任务 finally 里校验 token 后释放锁；
    //       请求线程不等待，立即返回旧数据
    //
    // - 穿透（查不存在的数据）→ 库里没有时写 "" 空值哨兵，短 TTL（2 分钟），后续请求直接返回 null
    // - 击穿（热点 key 过期瞬间并发回源）→ 逻辑过期 + 互斥锁，只有抢到锁的线程异步重建，其余线程返回旧数据
    // - 雪崩（大量 key 同时过期造成回源峰值）→ 物理 TTL = 基础 30 分钟 + 0~5 分钟随机抖动，打散过期时间


    // 根据类型查询店铺：
    // 1. 参数处理
    // 1.1 current 为空或小于 1 → 按第 1 页
    // 1.2 order 只认 asc/desc，其它值报参数错误
    // 2. 按 sortBy 分流：为空走距离排序（GEO），非空走数据库排序（热度 comments / 评分 score）
    // 3. 热度/评分排序（sortBy 非空）
    // 3.1 白名单校验，防止任意字段拼进 order by
    // 3.2 数据库分页按字段排序：默认降序（高优先），显式 asc 才升序；同值按 id 兜底
    // 3.3 传了坐标 → Java 里用 Haversine 补算 distance，前端照常显示
    // 4. 距离排序（sortBy 为空）
    // 4.1 坐标校验：
    //     - x、y 都不传 → 按 type_id 普通分页查库
    //     - 只传一个 → 参数错误
    // 4.2 坐标齐全 → 以 (x,y) 为圆心、5km 为半径 GEOSEARCH，取距离近/远的前 end 条
    // 4.3 截出当前页 id → 按 id 查库 → 按 id 重排恢复 GEO 的距离顺序 → 挂 distance
    // 4.4 GEO 里有、库里已没有的 id → ZREM 自愈，避免下次查询少条
    // 4.5 GEO 查询异常 → 降级为按 type_id 普通分页查库；有坐标时同样补算距离
    // 5. 所有分支统一返回 PageResult(list, hasMore)


    private final StringRedisTemplate stringRedisTemplate;

    private final ThreadPoolTaskExecutor cacheRebuildExecutor;

    /** 附近店铺查询半径，单位米 */
    private static final int SHOP_SEARCH_RADIUS_METERS = 5000;


    /**
     * 释放锁：只有 value 等于自己的 token 时才删除
     * GET 和 DEL 在 Redis 单线程里一次执行完，避免“判断时锁还是自己的，删除前锁已经过期被别人抢到”
     */
    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('del', KEYS[1]) "
                    + "else return 0 end",
            Long.class);


    /**
     * 根据id查询商铺信息
     */
    @Override
    public Result queryShopById(Long id) {
        // 逻辑过期（防击穿）+ 写“”（防穿透）
        Shop shop = queryWithLogicalExpire(id);
        if (shop == null) {
            return Result.fail("店铺不存在");
        }

        return Result.ok(shop);
    }

    // 逻辑过期解决缓存击穿
    private Shop queryWithLogicalExpire(Long id) {
        String cacheKey = RedisConstants.CACHE_SHOP_KEY + id;

        // 1.从redis查询店铺缓存
        String shopJson = stringRedisTemplate.opsForValue().get(cacheKey);

        // 2.判断缓存是否命中
        if (StrUtil.isBlank(shopJson)) {
            // 3.未命中（冷 key / 空值哨兵 / 被 update 删掉），统一回源
            return queryFromDbAndWriteCache(id);
        }

        // 4.命中：解析包装；旧格式（裸 Shop JSON）会被删 key 并回源
        RedisData redisData = parseRedisData(cacheKey, shopJson);
        if (redisData == null) {
            return queryFromDbAndWriteCache(id);
        }

        LocalDateTime expireTime = redisData.getExpireTime();
        Shop shop = toShop(redisData);

        // 5.判断是否过期
        if (expireTime.isAfter(LocalDateTime.now())) {
            // 5.1.未过期，返回店铺信息
            return shop;
        }

        // 5.2.已过期，需要缓存重建
        // 6.1.获取互斥锁；成功时返回本次持锁的 token
        String token = tryLock(RedisConstants.LOCK_SHOP_KEY + id);

        // 6.2.判断获取是否成功
        if (token != null) {
            // 6.3.成功，交给线程池异步重建：在重建缓存的同时先返回旧数据，而不是等到重建完成
            cacheRebuildExecutor.execute(() -> {
                try {
                    saveShop2Redis(id);
                } catch (Exception e) {
                    // 异步任务必须自己记日志：异常不会抛给调用方，会被线程池吞掉
                    log.error("缓存重建失败，shopId={}", id, e);
                } finally {
                    // 只删自己持有的锁，锁超时被别人抢走后不会误删
                    unlock(RedisConstants.LOCK_SHOP_KEY + id, token);
                }
            });
        }

        return shop;
    }

    /**
     * 未命中回源：查库并回填缓存。
     * 双重检查：回源时还要再读一次 Redis，从"发现未命中"到"准备查库"之间，别的线程可能已经把缓存填好了
     * 库里没有时写空值哨兵（防穿透），有则写 RedisData 包装。
     */
    private Shop queryFromDbAndWriteCache(Long id) {
        String cacheKey = RedisConstants.CACHE_SHOP_KEY + id;

        // 1.从redis查询店铺缓存
        String shopJson = stringRedisTemplate.opsForValue().get(cacheKey);

        // 2.判断是否是非空白字符串
        if (StrUtil.isNotBlank(shopJson)) {
            // 3.是：解析包装后返回；旧格式解析失败则已删 key，继续回源
            RedisData redisData = parseRedisData(cacheKey, shopJson);
            if (redisData != null) {
                return toShop(redisData);
            }
        } else if (shopJson != null) {
            // 空值哨兵：数据库里也没有，直接返回
            return null;
        }

        // 4.根据id查询数据库
        Shop shop = getById(id);

        // 5.数据库里不存在则将空值写入redis
        if (shop == null) {
            stringRedisTemplate.opsForValue().set(cacheKey, "",
                    RedisConstants.CACHE_NULL_TTL_MINUTES, TimeUnit.MINUTES);

            return null;
        }

        // 6.存在则将店铺数据写入redis（统一包装格式）
        saveShop2Redis(id, shop);

        return shop;
    }

    /**
     * 解析缓存中的 RedisData 包装，并兼容旧格式（裸 Shop JSON）。
     * 旧格式没有 expireTime，无法判断逻辑过期；这里直接删 key，由调用方回源。
     */
    private RedisData parseRedisData(String cacheKey, String shopJson) {
        RedisData redisData = JSONUtil.toBean(shopJson, RedisData.class);

        if (redisData.getExpireTime() == null) {
            stringRedisTemplate.delete(cacheKey);
            return null;
        }

        return redisData;
    }

    private Shop toShop(RedisData redisData) {
        return JSONUtil.toBean((JSONObject) redisData.getData(), Shop.class);
    }

    private void saveShop2Redis(Long id) {
        // 1.查询店铺数据
        Shop shop = getById(id);

        // 2.库里没有：写空值哨兵防穿透；不能写 data=null 的永久包装
        if (shop == null) {
            stringRedisTemplate.opsForValue().set(RedisConstants.CACHE_SHOP_KEY + id, "",
                    RedisConstants.CACHE_NULL_TTL_MINUTES, TimeUnit.MINUTES);
            return;
        }

        saveShop2Redis(id, shop);
    }

    private void saveShop2Redis(Long id, Shop shop) {
        // 1.封装逻辑过期时间
        RedisData redisData = new RedisData();

        // 2.写入：Shop → 包装(data) → JSON，同时带物理 TTL 兜底
        redisData.setData(shop);
        redisData.setExpireTime(LocalDateTime.now().plusSeconds(RedisConstants.CACHE_SHOP_LOGICAL_TTL_SECONDS));

        stringRedisTemplate.opsForValue().set(RedisConstants.CACHE_SHOP_KEY + id,
                JSONUtil.toJsonStr(redisData), randomShopTtlMinutes(), TimeUnit.MINUTES);
    }

    /**
     * 物理 TTL = 基础值 + [0, 抖动上界] 的随机分钟数。
     * 目的是把同一批 key 的失效时间打散，避免集中过期同时回源（雪崩）。
     */
    private static long randomShopTtlMinutes() {
        long base = RedisConstants.CACHE_SHOP_TTL_MINUTES;
        long jitter = RedisConstants.CACHE_SHOP_TTL_JITTER_MINUTES;

        // 拿到当前线程专属的随机数生成器，nextLong返回[0, bound)的随机long
        return base + ThreadLocalRandom.current().nextLong(jitter + 1);
    }

    /**
     * 获取互斥锁
     */
    private String tryLock(String key) {
        // 每次加锁写入唯一token
        String token = UUID.randomUUID().toString();
        Boolean flag = stringRedisTemplate.opsForValue().setIfAbsent(key, token,
                RedisConstants.LOCK_SHOP_TTL_SECONDS, TimeUnit.SECONDS);

        return Boolean.TRUE.equals(flag) ? token : null;
    }

    /**
     * 释放锁
     */
    private void unlock(String key, String token) {
        stringRedisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(key), token);
    }


    /**
     * 新增商铺信息
     */
    @Override
    public Result saveShop(Shop shop) {
        // 1.写入数据库
        save(shop);

        // 2.同步 GEO 索引：附近店铺只查 Redis GEO 不查库，不写这里新店就永远查不到
        addShopGeo(shop);

        // 3.返回店铺id
        return Result.ok(shop.getId());
    }


    /**
     * 更新商铺信息
     */
    @Override
    public Result update(Shop shop) {
        Long id = shop.getId();
        if (id == null) {
            return Result.fail("店铺id不能为空");
        }

        /*
         先改数据库再删缓存，尽可能避免并发问题（因为进程1从查库（此时缓存恰好失效）到写缓存是微秒级，有进程2更新数据库并删缓存的可能性小）
         若先删缓存再更新数据库，数据库写操作比缓存写操作慢，进程1删缓存后，容易出现进程2查库再写缓存的情况
         */
        // 1.更新前先取旧数据：GEO 要知道改动前的类型，才能把成员从旧类型的 key 里摘掉
        Shop before = getById(id);

        // 2.更新数据库（单条 SQL 自动提交，返回时已落库）
        updateById(shop);

        // 3.删缓存（此时数据库已提交，回源的读线程只会读到新值）
        stringRedisTemplate.delete(RedisConstants.CACHE_SHOP_KEY + id);

        // 4.同步 GEO 索引
        syncShopGeo(id, before);

        return Result.ok();
    }

    /**
     * 把店铺坐标写入对应类型的 GEO 集合
     */
    private void addShopGeo(Shop shop) {
        if (shop.getTypeId() == null || shop.getX() == null || shop.getY() == null) {
            return;
        }

        stringRedisTemplate.opsForGeo().add(
                RedisConstants.SHOP_GEO_KEY + shop.getTypeId(),
                new Point(shop.getX(), shop.getY()),
                String.valueOf(shop.getId()));
    }

    /**
     * 更新店铺后同步 GEO，以库里更新后的数据为准（updateById 会忽略 null 字段，拿库里的值最稳）。
     * 类型变了必须先从旧类型的 key 里删掉成员，否则它会继续出现在旧分类的附近列表里。
     */
    private void syncShopGeo(Long id, Shop before) {
        Shop after = getById(id);
        if (after == null) {
            return;
        }

        // 1.类型变了：从旧 key 摘掉
        if (before != null && before.getTypeId() != null
                && !Objects.equals(before.getTypeId(), after.getTypeId())) {
            stringRedisTemplate.opsForGeo().remove(
                    RedisConstants.SHOP_GEO_KEY + before.getTypeId(), String.valueOf(id));
        }

        // 2.按最新类型和坐标写入；GEOADD 是覆盖写，坐标没变时重复写也无害
        addShopGeo(after);
    }


    /**
     * 根据商铺类型分页查询商铺信息
     */
    @Override
    public Result queryShopByType(Integer typeId, Integer current, Double x, Double y,
                                  String sortBy, String order) {
        // 1.页码来自前端，可能是 0 或负数；下面 skip(负数) 会抛 IllegalArgumentException，
        // 统一兜底到第 1 页（current 理论上也不会是 null，防御一下）
        int pageNo = (current == null || current < 1) ? 1 : current;

        // 2.排序方向只接受 asc/desc，不传用默认；其它值直接报错，不静默忽略
        if (StrUtil.isNotBlank(order)
                && !"asc".equalsIgnoreCase(order) && !"desc".equalsIgnoreCase(order)) {
            return Result.fail("不支持的排序方向：" + order);
        }

        // 3.非距离排序：GEO 只能按距离排，所以按热度/评分走数据库分页
        if (StrUtil.isNotBlank(sortBy)) {
            // 白名单：只允许前端约定的两个字段，避免任意字段拼进 order by
            if (!"comments".equals(sortBy) && !"score".equals(sortBy)) {
                return Result.fail("不支持的排序方式：" + sortBy);
            }

            // 热度/评分默认高优先，只有显式传 asc 才是低优先
            boolean ascending = "asc".equalsIgnoreCase(order);
            return queryShopByTypeFromDb(typeId, pageNo, sortBy, ascending, x, y);
        }

        // 4.判断是否需要根据坐标查询：两个坐标都不传才走普通分页
        if (x == null && y == null) {
            return queryShopByTypeFromDb(typeId, pageNo, null, true, null, null);
        }

        // 只传一个坐标说明前端位置信息不完整，报错而不是静默退化成按 type_id 查库
        if (x == null || y == null) {
            return Result.fail("坐标参数不完整，需同时传入 x 和 y");
        }

        // 5.计算分页参数
        // 注意：GEOSEARCH 只支持 COUNT，没有 offset，
        // 所以取第 n 页只能让 Redis 先返回最近的 end 条，再丢掉前 from 条；
        // 拉取量随页码线性增长（第 n 页多拉 (n-1)*页大小 条）

        // 要跳过的条数（0 起算的下标起点）
        int from = (pageNo - 1) * SystemConstants.DEFAULT_PAGE_SIZE;

        // 从第 1 条算起总共要拿到第几条
        int end = pageNo * SystemConstants.DEFAULT_PAGE_SIZE;

        // 6.查询redis，按照距离排序、分页
        String key = RedisConstants.SHOP_GEO_KEY + typeId;

        // 必须显式指定排序方向：GEOSEARCH 不指定 ASC/DESC 时返回顺序无保证，
        // 而下面的 limit(end) + skip(from) 分页完全依赖“结果已按距离排好”
        // 距离默认近优先，只有显式传 desc 才是远优先
        RedisGeoCommands.GeoSearchCommandArgs args = RedisGeoCommands.GeoSearchCommandArgs
                .newGeoSearchArgs().includeDistance().limit(end);
        if ("desc".equalsIgnoreCase(order)) {
            args.sortDescending();
        } else {
            args.sortAscending();
        }

        GeoResults<RedisGeoCommands.GeoLocation<String>> results;
        try {
            results = stringRedisTemplate.opsForGeo()
                    .search(
                            key,
                            GeoReference.fromCoordinate(x, y),
                            new Distance(SHOP_SEARCH_RADIUS_METERS),
                            args
                    );
        } catch (Exception e) {
            // Redis 不可用时降级为按 type_id 查库，避免整个页面 500
            log.error("GEO 查询失败，降级按 type_id 查库，typeId={}, pageNo={}", typeId, pageNo, e);
            return queryShopByTypeFromDb(typeId, pageNo, null, true, x, y);
        }

        // 7.解析id：普通调用下 search 不会返回 null（只有 pipeline/事务模式下会），空结果是 content 为空的 GeoResults；
        // requireNonNull 只是向 IDE 表明这一点，这里不会真的抛
        List<GeoResult<RedisGeoCommands.GeoLocation<String>>> list =
                Objects.requireNonNull(results).getContent();

        if (list.size() <= from) {
            return Result.ok(new PageResult<>(Collections.emptyList(), false));
        }

        // 截取从from到end的部分
        List<Long> ids = new ArrayList<>(list.size());
        Map<String, Distance> distanceMap = new HashMap<>(list.size());

        list.stream()
                .skip(from)
                .forEach(result -> {
                    // 获取商铺id（getName()就是拿value）
                    String shopIdStr = result.getContent().getName();

                    // 脏数据：成员不是数字时跳过这条，避免整个请求 500
                    long shopId;
                    try {
                        shopId = Long.parseLong(shopIdStr);
                    } catch (NumberFormatException e) {
                        log.warn("GEO 成员不是数字，已跳过，key={}, member={}", key, shopIdStr);
                        return;
                    }
                    ids.add(shopId);

                    // 获取距离
                    Distance distance = result.getDistance();
                    distanceMap.put(shopIdStr, distance);
                });

        // 8.根据id查询商铺；IN 不保证顺序，查完按 ids 重排以保持 GEO 的距离顺序
        Map<Long, Shop> shopMap = listByIds(ids)
                .stream()
                .collect(Collectors.toMap(Shop::getId, shop -> shop));

        // 8.1 自愈：GEO 里有、库里已查不到的 id，从 GEO 中摘掉，下次查询不再少条
        List<String> missing = ids.stream()
                .filter(id -> !shopMap.containsKey(id))
                .map(String::valueOf)
                .collect(Collectors.toList());

        // remove 是 varargs（底层 ZREM），只收 String[]；toArray 不带参数返回 Object[]
        // 用 new String[0] 指定数组类型
        if (!missing.isEmpty()) {
            stringRedisTemplate.opsForGeo().remove(key, missing.toArray(new String[0]));
        }

        List<Shop> shops = ids.stream()
                .map(shopMap::get)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());

        for (Shop shop : shops) {
            shop.setDistance(distanceMap.get(String.valueOf(shop.getId())).getValue());
        }

        // 9.返回：拉满 end 条说明后面可能还有，否则到底了
        boolean hasMore = list.size() == end;

        return Result.ok(new PageResult<>(shops, hasMore));
    }

    /**
     * 不使用坐标的普通分页查询。
     * 既是「没传坐标」时的正常路径，也是 GEO 查询异常时的降级路径；
     * sortBy 为空时不排序，非空时按指定字段升/降序（调用方已做白名单校验）。
     * x、y 都传时顺带补上距离，让热度/评分排序和降级路径也能在前端显示距离。
     */
    private Result queryShopByTypeFromDb(Integer typeId, int pageNo, String sortBy, boolean ascending,
                                         Double x, Double y) {
        QueryChainWrapper<Shop> wrapper = query().eq("type_id", typeId);

        if (sortBy != null) {
            if (ascending) {
                wrapper.orderByAsc(sortBy);
            } else {
                wrapper.orderByDesc(sortBy);
            }

            // 同值时按 id 兜底，保证翻页顺序稳定，不会跨页重复/漏条
            wrapper.orderByAsc("id");
        }

        Page<Shop> page = wrapper.page(new Page<>(pageNo, SystemConstants.DEFAULT_PAGE_SIZE));

        List<Shop> shops = page.getRecords();
        if (x != null && y != null) {
            fillDistance(shops, x, y);
        }

        return Result.ok(new PageResult<>(shops, page.getCurrent() < page.getPages()));
    }

    /**
     * 按用户坐标给店铺补算直线距离（单位米），坐标缺失的店铺跳过。
     */
    private void fillDistance(List<Shop> shops, double x, double y) {
        for (Shop shop : shops) {
            if (shop.getX() == null || shop.getY() == null) {
                continue;
            }

            shop.setDistance(distanceMeters(x, y, shop.getX(), shop.getY()));
        }
    }

    /**
     * Haversine 公式：两个经纬度之间的球面距离，单位米。
     */
    private static double distanceMeters(double lng1, double lat1, double lng2, double lat2) {
        double earthRadius = 6371000;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * earthRadius * Math.asin(Math.sqrt(a));
    }


    /**
     * 根据关键字分页查询商铺：名称或商圈包含关键字即可
     */
    @Override
    public Result queryShopByName(String name, Integer current) {
        int pageNo = (current == null || current < 1) ? 1 : current;
        Page<Shop> page = query()
                .and(StrUtil.isNotBlank(name),
                        w -> w.like("name", name).or().like("area", name))
                .orderByAsc("id")
                .page(new Page<>(pageNo, SystemConstants.MAX_PAGE_SIZE));

        return Result.ok(new PageResult<>(page.getRecords(), page.getCurrent() < page.getPages()));
    }
}
