package com.hmdp.utils;

import com.hmdp.common.constant.RedisConstants;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

@Component
@RequiredArgsConstructor
public class RedisIdWorker {

    private final StringRedisTemplate stringRedisTemplate;

    private static final long BEGIN_TIMESTAMP = 1640995200;
    private static final int COUNT_BITS = 32;
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy:MM:dd");

    public long nextId(String keyPrefix) {
        // 1.生成时间戳：用绝对 epoch 秒，日期 key 用同一时刻的本地日期
        ZonedDateTime now = ZonedDateTime.now();

        long timeStamp = now.toEpochSecond() - BEGIN_TIMESTAMP;

        // 2.生成序列号
        // 2.1.获取当前日期，精确到天
        String date = now.format(DATE_FORMATTER);

        // 2.2.自增长（忽略警告，此处不可能NPE，因为INCR会在key不存在时自动初始化）
        long count = Objects.requireNonNull(stringRedisTemplate.opsForValue().increment(
                RedisConstants.ID_WORKER_KEY_PREFIX + keyPrefix + ":" + date));

        // 3.拼接并返回
        return timeStamp << COUNT_BITS | count;
    }

}
