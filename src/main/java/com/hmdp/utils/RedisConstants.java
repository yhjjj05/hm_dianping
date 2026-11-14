package com.hmdp.utils;

public class RedisConstants {

    // 登录
    public static final String LOGIN_CODE_KEY = "login:code:";
    public static final Long LOGIN_CODE_TTL = 2L;
    public static final String LOGIN_CODE_FAIL_KEY = "login:code:fail:";
    public static final Long LOGIN_CODE_MAX_FAIL = 5L;
    public static final String LOGIN_CODE_COOLDOWN_KEY = "login:code:cooldown:";
    public static final Long LOGIN_CODE_COOLDOWN_TTL = 60L;
    public static final String LOGIN_CODE_DAILY_KEY = "login:code:daily:";
    public static final Long LOGIN_CODE_DAILY_MAX = 10L;
    public static final String LOGIN_USER_KEY = "login:token:";
    public static final Long LOGIN_USER_TTL = 30L;
    /** 剩余有效期低于该值（分钟）时才续期，避免每个请求都写 Redis */
    public static final Long LOGIN_USER_REFRESH_THRESHOLD = 10L;

    // 商铺缓存
    public static final Long CACHE_NULL_TTL = 2L;
    public static final Long CACHE_SHOP_TTL = 30L;
    /** 逻辑过期时间（秒）：未超过时直接返回，超过后异步重建 */
    public static final Long CACHE_SHOP_LOGICAL_TTL_SECONDS = 30L;
    public static final String CACHE_SHOP_KEY = "cache:shop:";

    // 商铺缓存锁
    public static final String LOCK_SHOP_KEY = "lock:shop:";
    public static final Long LOCK_SHOP_TTL = 10L;

    // 其他
    public static final String SECKILL_STOCK_KEY = "seckill:stock:";
    public static final String BLOG_LIKED_KEY = "blog:liked:";
    public static final String FEED_KEY = "feed:";
    public static final String SHOP_GEO_KEY = "shop:geo:";
    public static final String USER_SIGN_KEY = "sign:";
}
