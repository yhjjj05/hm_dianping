package com.hmdp.task;

import com.hmdp.common.constant.RedisConstants;
import com.hmdp.pojo.entity.Shop;
import com.hmdp.service.IShopService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 启动时重建店铺 GEO 索引（shop:geo:{typeId}）。
 * <p>
 * 附近店铺查询完全依赖这份索引，而它和 tb_shop 是两份数据，
 * 启动时整表重建可以顺手修掉手工改库/删店造成的漂移（脏 member、缺 member）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShopGeoInitializer implements ApplicationRunner {

    private final IShopService shopService;

    private final StringRedisTemplate stringRedisTemplate;

    @Override
    public void run(ApplicationArguments args) {
        try {
            rebuild();
        } catch (Exception e) {
            // 初始化失败不能阻断启动：附近店铺会返回空列表，其他功能不受影响
            log.error("店铺 GEO 索引初始化失败", e);
        }
    }

    private void rebuild() {
        // 1.删掉旧索引：不删的话，手工从库里删掉/改了类型的店铺会一直残留在 GEO 里
        // 用 SCAN 而不是 KEYS，避免在大 key 空间下阻塞 Redis
        try (Cursor<String> cursor = stringRedisTemplate.scan(
                ScanOptions.scanOptions().match(RedisConstants.SHOP_GEO_KEY + "*").count(100).build())) {
            cursor.forEachRemaining(stringRedisTemplate::delete);
        }

        // 2.按类型分组；坐标或类型缺失的店铺进不了 GEO，先过滤掉
        Map<Long, List<Shop>> byType = shopService.list().stream()
                .filter(shop -> shop.getTypeId() != null && shop.getX() != null && shop.getY() != null)
                .collect(Collectors.groupingBy(Shop::getTypeId));

        // 3.每个类型一条 GEOADD 命令批量写入
        for (Map.Entry<Long, List<Shop>> entry : byType.entrySet()) {
            List<RedisGeoCommands.GeoLocation<String>> locations = new ArrayList<>(entry.getValue().size());
            for (Shop shop : entry.getValue()) {
                locations.add(new RedisGeoCommands.GeoLocation<>(
                        String.valueOf(shop.getId()),
                        new Point(shop.getX(), shop.getY())));
            }
            stringRedisTemplate.opsForGeo().add(RedisConstants.SHOP_GEO_KEY + entry.getKey(), locations);
        }

        log.info("店铺 GEO 索引重建完成：{} 个类型，{} 家店铺",
                byType.size(), byType.values().stream().mapToInt(List::size).sum());
    }
}
