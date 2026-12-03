package com.hmdp.common.constant;

public class RedisConstants {

    // 登录
    /** 手机验证码，value 为验证码 */
    public static final String LOGIN_CODE_KEY = "login:code:";
    public static final Long LOGIN_CODE_TTL = 2L;

    /** 验证码校验失败次数 */
    public static final String LOGIN_CODE_FAIL_KEY = "login:code:fail:";
    public static final Long LOGIN_CODE_MAX_FAIL = 5L;

    /** 验证码发送冷却标记 */
    public static final String LOGIN_CODE_COOLDOWN_KEY = "login:code:cooldown:";
    public static final Long LOGIN_CODE_COOLDOWN_TTL = 60L;

    /** 手机号当日验证码发送次数 */
    public static final String LOGIN_CODE_DAILY_KEY = "login:code:daily:";
    public static final Long LOGIN_CODE_DAILY_MAX = 10L;

    /** 密码登录失败次数 */
    public static final String LOGIN_PASSWORD_FAIL_KEY = "login:pwd:fail:";
    /** 密码最大错误次数，超过后锁定一段时间 */
    public static final Long LOGIN_PASSWORD_MAX_FAIL = 5L;
    /** 密码错误计数的过期时间（分钟），到期自动解锁 */
    public static final Long LOGIN_PASSWORD_FAIL_TTL = 15L;

    /** 登录态，Hash 结构存用户信息 */
    public static final String LOGIN_USER_KEY = "login:token:";
    public static final Long LOGIN_USER_TTL = 30L;
    /** 剩余有效期低于该值（分钟）时才续期，避免每个请求都写 Redis */
    public static final Long LOGIN_USER_REFRESH_THRESHOLD = 10L;

    // 店铺缓存
    /** 店铺缓存，value 为店铺 JSON */
    public static final String CACHE_SHOP_KEY = "cache:shop:";
    /** 物理 TTL 基础值（分钟）：远大于逻辑过期时间，兜底清理长期不再访问的 key */
    public static final Long CACHE_SHOP_TTL_MINUTES = 30L;

    public static final Long CACHE_NULL_TTL_MINUTES = 2L;

    /** 物理 TTL 随机抖动上界（分钟）：实际 TTL 在 [基础值, 基础值 + 抖动] 内随机，避免同一批 key 同时失效（雪崩） */
    public static final Long CACHE_SHOP_TTL_JITTER_MINUTES = 5L;
    /** 逻辑过期时间（秒）：未超过时直接返回，超过后异步重建 */
    public static final Long CACHE_SHOP_LOGICAL_TTL_SECONDS = 30L;

    // 店铺缓存锁
    /** 重建店铺缓存的互斥锁，value 为锁标识 */
    public static final String LOCK_SHOP_KEY = "lock:shop:";
    public static final Long LOCK_SHOP_TTL_SECONDS = 10L;

    // 秒杀
    /** 秒杀库存 key，value 为剩余库存 */
    public static final String SECKILL_STOCK_KEY = "seckill:stock:";

    /** 秒杀下单用户集合 key，Set 成员为 userId，用于一人一单判断 */
    public static final String SECKILL_ORDER_KEY = "seckill:order:";

    /** 秒杀时间窗 key，Hash 结构：begin/end 两个字段，值为 epoch 秒，供 Lua 校验活动是否开始/结束 */
    public static final String SECKILL_TIME_KEY = "seckill:time:";

    /** 秒杀 key 的 TTL 缓冲（秒）：活动结束后再保留 1 天，覆盖结算/对账窗口，之后由 Redis 自动清理 */
    public static final Long SECKILL_KEY_BUFFER_SECONDS = 86400L;
    /** 秒杀 key 的最小 TTL（秒）：endTime 已过去时兜底，避免 expire 传非正数导致 key 被立刻删除 */
    public static final Long SECKILL_KEY_MIN_TTL_SECONDS = 3600L;

    // 其他
    /** 全局唯一 ID 的计数器前缀，完整 key 为 icr:{业务}:{yyyy:MM:dd} */
    public static final String ID_WORKER_KEY_PREFIX = "icr:";

    public static final String BLOG_LIKED_KEY = "blog:liked:";

    /** 评论点赞集合，ZSet 成员为点赞用户 id，score 为点赞时间戳 */
    public static final String COMMENT_LIKED_KEY = "comment:liked:";
    public static final String FEED_KEY = "feed:";
    public static final String SHOP_GEO_KEY = "shop:geo:";
    public static final String USER_SIGN_KEY = "sign:";
}
