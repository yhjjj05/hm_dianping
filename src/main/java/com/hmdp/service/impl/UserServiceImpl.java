package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.UUID;
import cn.hutool.core.util.DesensitizedUtil;
import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.BCrypt;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.pojo.dto.LoginFormDTO;
import com.hmdp.pojo.dto.PasswordResetDTO;
import com.hmdp.pojo.dto.PasswordUpdateDTO;
import com.hmdp.common.Result;
import com.hmdp.pojo.dto.UserDTO;
import com.hmdp.pojo.dto.UserProfileUpdateDTO;
import com.hmdp.pojo.entity.User;
import com.hmdp.pojo.entity.UserInfo;
import com.hmdp.mapper.SignMapper;
import com.hmdp.mapper.UserMapper;
import com.hmdp.pojo.entity.Sign;
import com.hmdp.service.IUserInfoService;
import com.hmdp.service.IUserService;
import com.hmdp.common.constant.RedisConstants;
import com.hmdp.utils.RegexUtils;
import com.hmdp.common.constant.SystemConstants;
import com.hmdp.common.UserHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.connection.BitFieldSubCommands;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
@RequiredArgsConstructor
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {


    // 用户登录功能：
    // 1. 发送验证码：校验手机号 → 60 秒冷却（setIfAbsent）→ 每日上限 10 次（INCR，首次设到次日零点）
    //    → 生成 6 位码存 login:code:{phone}（2 分钟）→ 重置失败计数；开发环境日志输出明文
    // 2. 验证码登录：校验手机号 → Lua 原子校验并消费验证码
    //    （0 不存在 / 1 通过并删除 / -1 错误 / -2 错误次数过多）→ 按手机号查用户
    //    → 不存在则自动注册（唯一索引兜底并发）→ 签发 token
    // 3. 密码登录：校验手机号 → 先查 login:pwd:fail:{phone}，达到 5 次直接拒绝，不查库不跑 BCrypt
    //    → 用户不存在或未设置密码统一提示 → BCrypt 校验（超过 32 位直接判错）
    //    → 失败 INCR 计数，首次失败设 15 分钟 TTL，第 5 次直接返回锁定提示
    //    → 成功删除计数 → 签发 token
    // 4. 签发 token：UUID 生成 token → Hash 存 id/nickName/icon
    //    → MULTI/EXEC 原子写 Hash + EXPIRE 30 分钟（避免出现没有 TTL 的 token）
    // 5. 登录态：RefreshTokenInterceptor 解析 token 写入 UserHolder，剩余 TTL 不足 10 分钟才续期；
    //    LoginInterceptor 对未登录请求返回 401；登出删除 token，重复登出幂等
    // 6. 设置/修改密码（需登录）：未设置时直接设；已设置必须校验原密码，
    //    新密码 6~32 位且不能与原密码相同，BCrypt 存储
    // 7. 忘记密码（免登录）：先用验证码原子消费证明手机号归属 → 用户不存在则失败
    //    → BCrypt 更新密码 → 清空密码错误计数（解除锁定）
    // 8. 个人资料：me 以数据库为准并返回 hasPassword；queryUserById 供他人主页使用，
    //    只回传 id/昵称/头像，不泄露手机号和密码；info 读 tb_user_info；
    //    updateProfile 写 tb_user 的昵称/头像 + tb_user_info（无记录则新建），并同步 Redis 快照
    //
    // 密码锁定：
    // 15 分钟窗口从第一次失败开始，INCR 不续期，所以到第 5 次时可能已不足 15 分钟；
    // passwordLockResult 用 getExpire 读实际剩余时间，提示里带「X 分钟/X 秒」，前端据此倒计时。
    //
    // 用户签到（Redis BitMap，按「本月」统计）：
    // 1. 签到：按业务时区（Asia/Shanghai）取年月 → 拼 key sign:{userId}:{yyyy/MM}
    //    → SETBIT offset=日-1 置 1；该命令返回旧值，false 表示今天首次签到
    // 2. 落库：仅首次签到写 tb_sign（user_id/year/month/date/is_backup），
    //    重复签到靠 (user_id,date) 唯一索引 + 捕获 DuplicateKeyException 兜底
    // 3. 过期：EXPIREAT 把本月 key 保留到下月结束（固定绝对时间点，每日重设也不续期），避免 key 堆积
    // 4. 返回：SETBIT 后直接统计连续天数并返回，前端无需再请求 /sign/count
    // 5. 统计：BITFIELD u{日} 一次读出 1 号到今天的所有 bit（最低位=今天）→ 从低位往前数
    //    → 遇 0 中断，得到「本月截至今天」的连续天数；今天未签为 0，跨月不累计


    private final StringRedisTemplate stringRedisTemplate;

    private final IUserInfoService userInfoService;

    private final SignMapper signMapper;

    /**
     * 是否在日志中输出验证码明文，仅开发环境开启（见 application-dev.yaml）
     */
    @Value("${hmdp.login.code-log-enabled:false}")
    private boolean codeLogEnabled;

    /**
     * 签到用的业务时区：签到、连续天数、跨月/跨日都按东八区算
     */
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    /**
     * 签到 key 的月份后缀格式（如 ":2026/12"）
     */
    private static final DateTimeFormatter SIGN_KEY_SUFFIX_FORMATTER = DateTimeFormatter.ofPattern(":yyyy/MM");


    /**
     * 校验并消费验证码，同时统计错误次数。
     * KEYS[1]：验证码 key；KEYS[2]：错误次数 key
     * ARGV[1]：用户输入的验证码；ARGV[2]：最大错误次数；ARGV[3]：错误次数 key 的兜底 TTL（秒）
     * 0 验证码不存在；1 校验通过并删除；-1 验证码错误；-2 错误次数过多，验证码已作废
     */
    private static final DefaultRedisScript<Long> VERIFY_CODE_SCRIPT = new DefaultRedisScript<>(
            "local cacheCode = redis.call('get', KEYS[1]); " +
                    // 如果 key 不存在，Lua 里得到的是 false
                    "if cacheCode == false then return 0 end; " +
                    // 验证码匹配
                    "if cacheCode == ARGV[1] then " +
                    "redis.call('del', KEYS[1]); " +
                    "redis.call('del', KEYS[2]); " +
                    "return 1 end; " +
                    // 验证码不匹配，累计失败次数
                    "local ttl = redis.call('ttl', KEYS[1]); " +
                    "local fails = redis.call('incr', KEYS[2]); " +
                    "if fails == 1 then " +
                    "if ttl > 0 then redis.call('expire', KEYS[2], ttl) " +
                    "else redis.call('expire', KEYS[2], ARGV[3]) end end; " +
                    // 判断是否超过最大次数
                    "if fails >= tonumber(ARGV[2]) then " +
                    "redis.call('del', KEYS[1]); " +
                    "redis.call('del', KEYS[2]); " +
                    "return -2 end; " +
                    "return -1",
            Long.class);


    /**
     * 发送手机验证码
     */
    @Override
    public Result sendCode(String phone) {
        // 校验手机号
        if (RegexUtils.isPhoneInvalid(phone)) {
            // 不符合，返回错误信息
            return Result.fail("手机号格式错误");
        }

        // 同一手机号 60 秒内只允许发送一次，防止前端倒计时被绕过
        Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(
                RedisConstants.LOGIN_CODE_COOLDOWN_KEY + phone,
                "1",
                RedisConstants.LOGIN_CODE_COOLDOWN_TTL,
                TimeUnit.SECONDS);

        if (Boolean.FALSE.equals(acquired)) {
            return Result.fail("发送验证码过于频繁，请稍后再试");
        }

        // 每日发送次数上限，防止单个号码被长期轰炸
        String dailyKey = RedisConstants.LOGIN_CODE_DAILY_KEY + phone;
        Long dailyCount = stringRedisTemplate.opsForValue().increment(dailyKey);

        if (dailyCount != null && dailyCount == 1L) {
            // 首次发送时设置到次日零点过期
            LocalDateTime now = LocalDateTime.now();
            long seconds = Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay()).getSeconds();
            stringRedisTemplate.expire(dailyKey, seconds, TimeUnit.SECONDS);
        }

        if (dailyCount != null && dailyCount > RedisConstants.LOGIN_CODE_DAILY_MAX) {
            // 本次不发送，释放冷却，避免用户白白多等 60 秒
            stringRedisTemplate.delete(RedisConstants.LOGIN_CODE_COOLDOWN_KEY + phone);
            return Result.fail("今日验证码发送次数已达上限，请明天再试");
        }

        // 符合，生成验证码
        String code = RandomUtil.randomNumbers(6);

        // 保存验证码到redis
        stringRedisTemplate.opsForValue().set(RedisConstants.LOGIN_CODE_KEY + phone, code, RedisConstants.LOGIN_CODE_TTL, TimeUnit.MINUTES);

        // 重新发码时重置错误次数
        stringRedisTemplate.delete(RedisConstants.LOGIN_CODE_FAIL_KEY + phone);

        // 发送验证码；验证码明文仅在开发环境输出，避免生产日志泄露
        log.debug("发送验证码成功，手机号：{}，验证码：{}",
                DesensitizedUtil.mobilePhone(phone), codeLogEnabled ? code : "******");

        return Result.ok();
    }


    /**
     * 登录功能
     *
     * @param loginForm 登录参数，包含手机号、验证码；或者手机号、密码
     */
    @Override
    public Result login(LoginFormDTO loginForm) {
        // 校验手机号
        String phone = loginForm.getPhone();
        if (RegexUtils.isPhoneInvalid(phone)) {
            // 不符合，返回错误信息
            return Result.fail("手机号格式错误");
        }

        // 传了密码就走密码登录，否则走验证码登录
        if (StrUtil.isNotBlank(loginForm.getPassword())) {
            return loginByPassword(phone, loginForm.getPassword());
        }

        if (StrUtil.isBlank(loginForm.getCode())) {
            return Result.fail("请输入验证码或密码");
        }

        return loginByCode(phone, loginForm.getCode());
    }

    /**
     * 密码登录：只允许已设置密码的老用户登录，不自动注册
     */
    private Result loginByPassword(String phone, String password) {
        String failKey = RedisConstants.LOGIN_PASSWORD_FAIL_KEY + phone;

        // 错误次数达到上限直接拒绝，key 到期后自动解锁
        String failCount = stringRedisTemplate.opsForValue().get(failKey);
        if (failCount != null && Long.parseLong(failCount) >= RedisConstants.LOGIN_PASSWORD_MAX_FAIL) {
            return passwordLockResult(failKey);
        }

        User user = query().eq("phone", phone).one();

        // 用户不存在或未设置密码时统一提示，且不自动注册
        if (user == null || StrUtil.isBlank(user.getPassword())) {
            return Result.fail("该账号未设置密码，请使用验证码登录后设置");
        }

        // 超长密码直接判错，避免把超大字符串交给 BCrypt；正常密码最长 32 位
        if (password.length() > 32 || !BCrypt.checkpw(password, user.getPassword())) {
            // 记录失败次数；首次失败时设置过期时间，之后在同一次窗口内累加
            Long fails = stringRedisTemplate.opsForValue().increment(failKey);

            // 首次输错就创建key了，就开始15min倒计时了，所以passwordLockResult要计算ttl
            // 而不是直接返回“15分钟后重试”
            if (fails != null && fails == 1L) {
                stringRedisTemplate.expire(failKey, RedisConstants.LOGIN_PASSWORD_FAIL_TTL, TimeUnit.MINUTES);
            }

            // 本次刚好达到上限，直接返回锁定提示，让前端马上进入倒计时
            if (fails != null && fails >= RedisConstants.LOGIN_PASSWORD_MAX_FAIL) {
                return passwordLockResult(failKey);
            }

            return Result.fail("手机号或密码错误");
        }

        // 登录成功清除失败计数
        stringRedisTemplate.delete(failKey);

        return issueToken(user);
    }

    /**
     * 密码错误达到上限后的提示，带上剩余锁定时间，方便前端倒计时
     */
    private Result passwordLockResult(String failKey) {
        Long ttl = stringRedisTemplate.getExpire(failKey, TimeUnit.SECONDS);
        long seconds = (ttl != null && ttl > 0) ? ttl : RedisConstants.LOGIN_PASSWORD_FAIL_TTL * 60;

        // 向上取整
        // 还剩14分59秒，向下取整会说「请14分钟后再试」，用户14分钟后回来仍被锁，会以为没生效；向上取整宁可多说几十秒。
        String wait = seconds >= 60 ? ((seconds + 59) / 60) + " 分钟" : seconds + " 秒";
        return Result.fail("密码错误次数过多，请 " + wait + "后再试");
    }


    /**
     * 验证码登录：校验并消费验证码，用户不存在时自动注册
     */
    private Result loginByCode(String phone, String code) {
        // 校验验证码：匹配则原子删除，保证只能用一次；错误次数过多则作废验证码
        Long verifyResult = consumeLoginCode(phone, code);

        if (verifyResult == null || verifyResult != 1L) {
            return codeFailResult(verifyResult);
        }

        // 一致，根据手机号查数据库
        User user = query().eq("phone", phone).one();

        // 该用户不存在，创建新用户并保存
        if (user == null) {
            try {
                user = createUserWithPhone(phone);
            } catch (DuplicateKeyException e) {
                // 并发下另一个请求已经创建了该用户，唯一索引拦下了本次插入，重新查询即可
                user = query().eq("phone", phone).one();
            }
        }

        return issueToken(user);
    }

    /**
     * 校验并消费短信验证码：匹配则原子删除，保证只能用一次；错误次数过多则作废验证码
     */
    private Long consumeLoginCode(String phone, String code) {
        return stringRedisTemplate.execute(
                VERIFY_CODE_SCRIPT,
                Arrays.asList(
                        RedisConstants.LOGIN_CODE_KEY + phone,
                        RedisConstants.LOGIN_CODE_FAIL_KEY + phone),
                code == null ? "" : code,
                String.valueOf(RedisConstants.LOGIN_CODE_MAX_FAIL),
                String.valueOf(RedisConstants.LOGIN_CODE_TTL * 60));
    }

    /**
     * 把验证码校验结果转换成给前端的提示
     */
    private Result codeFailResult(Long verifyResult) {
        if (verifyResult != null && verifyResult == -2L) {
            return Result.fail("验证码错误次数过多，请重新获取");
        }

        // 返回0或-1：验证码不存在/已过期/已作废 或 验证码错误，但次数未满上限
        return Result.fail("验证码错误");
    }

    private User createUserWithPhone(String phone) {
        // 创建用户
        User user = new User();
        user.setPhone(phone);
        user.setNickName(SystemConstants.USER_NICK_NAME_PREFIX + RandomUtil.randomString(8));

        // 保存用户
        save(user);

        return user;
    }

    /**
     * 为已确认身份的用户签发登录令牌
     */
    private Result issueToken(User user) {
        // 保存用户信息到redis
        // 随机生成token，作为登录令牌
        String token = UUID.randomUUID().toString(true);

        // 将User对象转为UserDTO再转为HashMap存储
        UserDTO userDTO = BeanUtil.copyProperties(user, UserDTO.class);

        Map<String, Object> map = new HashMap<>();
        map.put("id", userDTO.getId().toString());
        if (userDTO.getNickName() != null) {
            map.put("nickName", userDTO.getNickName());
        }
        if (userDTO.getIcon() != null) {
            map.put("icon", userDTO.getIcon());
        }

        // 存储用户信息并设置有效期
        saveUserToken(token, map);

        // 返回token
        return Result.ok(token);
    }

    /**
     * 保存登录用户信息并设置过期时间
     * <p>
     * 写入 Hash 和设置 TTL 放在同一个事务中执行，避免前者成功、后者失败时留下没有过期时间的 token
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void saveUserToken(String token, Map<String, Object> map) {
        String key = RedisConstants.LOGIN_USER_KEY + token;

        // execute(...)是RedisTemplate的方法，它从连接池拿一条连接、绑定到当前线程、把连接交给回调，回调结束后释放连接。
        stringRedisTemplate.execute(new SessionCallback<Object>() {
            @Override
            public Object execute(RedisOperations operations) throws DataAccessException {
                // 向Redis发送MULTI，开启事务
                operations.multi();
                operations.opsForHash().putAll(key, map);
                operations.expire(key, RedisConstants.LOGIN_USER_TTL, TimeUnit.MINUTES);
                return operations.exec();
            }
        });
    }


    /**
     * 登出功能：删除 Redis 中的登录令牌，令牌立即失效
     * 重复登出或令牌已过期时同样返回成功，保证幂等
     */
    @Override
    public Result logout(String token) {
        if (StrUtil.isNotBlank(token)) {
            stringRedisTemplate.delete(RedisConstants.LOGIN_USER_KEY + token);
        }
        return Result.ok();
    }


    /**
     * 获取当前登录用户的最新资料，以数据库为准
     */
    @Override
    public Result me() {
        Long userId = UserHolder.getUser().getId();
        User user = getById(userId);
        if (user == null) {
            return Result.fail("用户不存在");
        }

        UserDTO userDTO = BeanUtil.copyProperties(user, UserDTO.class);
        // 密码明文不回传，只告诉前端是否已设置
        userDTO.setHasPassword(StrUtil.isNotBlank(user.getPassword()));
        return Result.ok(userDTO);
    }


    /**
     * 根据用户 id 查询扩展资料，没有记录时返回空数据
     */
    @Override
    public Result info(Long userId) {
        UserInfo info = userInfoService.getById(userId);
        if (info == null) {
            return Result.ok();
        }

        info.setCreateTime(null);
        info.setUpdateTime(null);
        return Result.ok(info);
    }


    /**
     * 根据用户 id 查询公开资料（昵称、头像），不含手机号和密码
     */
    @Override
    public Result queryUserById(Long userId) {
        if (userId == null) {
            return Result.fail("用户 id 不能为空");
        }

        User user = getById(userId);
        if (user == null) {
            return Result.fail("用户不存在");
        }

        // 只拷贝公开字段，手机号、密码不外泄
        UserDTO userDTO = BeanUtil.copyProperties(user, UserDTO.class);
        return Result.ok(userDTO);
    }


    /**
     * 更新当前用户资料：昵称/头像写 tb_user，介绍/城市/性别/生日写 tb_user_info
     * 只更新请求里非 null 的字段，tb_user_info 没有记录时新建
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Result updateProfile(UserProfileUpdateDTO dto, String token) {
        if (dto == null) {
            return Result.fail("资料不能为空");
        }

        if (dto.getNickName() != null) {
            if (StrUtil.isBlank(dto.getNickName())) {
                return Result.fail("昵称不能为空");
            }

            if (dto.getNickName().length() > 32) {
                return Result.fail("昵称不能超过 32 个字符");
            }
        }

        if (dto.getIntroduce() != null && dto.getIntroduce().length() > 128) {
            return Result.fail("个人介绍不能超过 128 个字符");
        }

        if (dto.getCity() != null && dto.getCity().length() > 64) {
            return Result.fail("城市名称不能超过 64 个字符");
        }

        Long userId = UserHolder.getUser().getId();

        // 1.更新 tb_user 的昵称和头像
        if (dto.getNickName() != null || dto.getIcon() != null) {
            User user = new User();
            user.setId(userId);
            user.setNickName(dto.getNickName());
            user.setIcon(dto.getIcon());

            updateById(user);
        }

        // 2.更新 tb_user_info，没有记录时新建
        boolean hasInfoUpdate = dto.getIntroduce() != null || dto.getCity() != null
                || dto.getGender() != null || dto.getBirthday() != null;

        if (hasInfoUpdate) {
            UserInfo info = userInfoService.getById(userId);
            if (info == null) {
                info = new UserInfo();

                info.setUserId(userId);
                fillUserInfo(info, dto);

                userInfoService.save(info);
            } else {
                fillUserInfo(info, dto);
                userInfoService.updateById(info);
            }
        }

        // 3.同步登录缓存里的昵称和头像，避免 UserHolder 读到旧资料
        if (StrUtil.isNotBlank(token) && (dto.getNickName() != null || dto.getIcon() != null)) {
            String key = RedisConstants.LOGIN_USER_KEY + token;

            if (dto.getNickName() != null) {
                stringRedisTemplate.opsForHash().put(key, "nickName", dto.getNickName());
            }
            if (dto.getIcon() != null) {
                stringRedisTemplate.opsForHash().put(key, "icon", dto.getIcon());
            }
        }

        return Result.ok();
    }

    private void fillUserInfo(UserInfo info, UserProfileUpdateDTO dto) {
        if (dto.getIntroduce() != null) {
            info.setIntroduce(dto.getIntroduce());
        }
        if (dto.getCity() != null) {
            info.setCity(dto.getCity());
        }
        if (dto.getGender() != null) {
            info.setGender(dto.getGender());
        }
        if (dto.getBirthday() != null) {
            info.setBirthday(dto.getBirthday());
        }
    }


    /**
     * 设置或修改登录密码：未设置过时直接设置，已有密码时必须校验原密码
     */
    @Override
    public Result updatePassword(PasswordUpdateDTO dto) {
        if (dto == null || StrUtil.isBlank(dto.getNewPassword())) {
            return Result.fail("新密码不能为空");
        }

        String newPassword = dto.getNewPassword();
        if (newPassword.length() < 6 || newPassword.length() > 32) {
            return Result.fail("密码长度需在 6~32 位之间");
        }

        Long userId = UserHolder.getUser().getId();
        User user = getById(userId);
        if (user == null) {
            return Result.fail("用户不存在");
        }

        if (StrUtil.isNotBlank(user.getPassword())) {
            if (StrUtil.isBlank(dto.getOldPassword())
                    || !BCrypt.checkpw(dto.getOldPassword(), user.getPassword())) {
                return Result.fail("原密码错误");
            }

            if (BCrypt.checkpw(newPassword, user.getPassword())) {
                return Result.fail("新密码不能与原密码相同");
            }
        }

        User update = new User();
        update.setId(userId);
        update.setPassword(BCrypt.hashpw(newPassword, BCrypt.gensalt()));
        updateById(update);

        return Result.ok();
    }

    /**
     * 忘记密码：凭短信验证码重置密码，不要求原密码
     * 验证码即身份凭证，复用登录验证码的发送冷却、次数上限和一次性消费
     */
    @Override
    public Result resetPassword(PasswordResetDTO dto) {
        if (dto == null) {
            return Result.fail("参数不能为空");
        }

        String phone = dto.getPhone();
        if (RegexUtils.isPhoneInvalid(phone)) {
            return Result.fail("手机号格式错误");
        }

        String newPassword = dto.getNewPassword();
        if (StrUtil.isBlank(newPassword) || newPassword.length() < 6 || newPassword.length() > 32) {
            return Result.fail("密码长度需在 6~32 位之间");
        }

        // 先校验验证码：通过后会立即删除，避免被重复用来重置
        Long verifyResult = consumeLoginCode(phone, dto.getCode());
        if (verifyResult == null || verifyResult != 1L) {
            return codeFailResult(verifyResult);
        }

        User user = query().eq("phone", phone).one();
        if (user == null) {
            return Result.fail("该手机号未注册");
        }

        User update = new User();
        update.setId(user.getId());
        update.setPassword(BCrypt.hashpw(newPassword, BCrypt.gensalt()));
        updateById(update);

        // 重置成功顺带解掉密码错误锁定，避免用户改完密码仍被锁
        stringRedisTemplate.delete(RedisConstants.LOGIN_PASSWORD_FAIL_KEY + phone);

        return Result.ok();
    }


    /**
     * 用户签到
     */
    @Override
    public Result sign() {
        // 1.获取当前用户
        Long userId = UserHolder.getUser().getId();

        // 2.获取年月（按业务时区，避免 UTC 服务器把当天算成前一天）
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);

        // 3.拼接 key
        String key = signKey(userId, now);

        // 4.获取当日具体天数
        int dayOfMonth = now.getDayOfMonth();

        // 5.写入 redis；setBit 返回该位原来的值，false 说明本次是今天第一次签到
        boolean alreadySigned = Boolean.TRUE.equals(
                stringRedisTemplate.opsForValue().setBit(key, dayOfMonth - 1, true));

        // 6.首次签到落库，作为 Redis 之外的持久化依据（重复签到不重复插入）
        if (!alreadySigned) {
            Sign sign = new Sign()
                    .setUserId(userId)
                    .setYear(now.getYear())
                    .setMonth(now.getMonthValue())
                    .setDate(now.toLocalDate())
                    .setIsBackup(0);

            try {
                signMapper.insert(sign);
            } catch (DuplicateKeyException e) {
                // 唯一索引兜底：Redis 被清空后重签会走到这里，记录已存在，忽略即可
                log.debug("签到记录已存在，userId={}, date={}", userId, now.toLocalDate());
            }
        }

        // 7.设置过期时间：本月 key 保留到下月结束（月初统计连续天数还要读上月 key）
        LocalDateTime expireTime = now.toLocalDate().withDayOfMonth(1).plusMonths(2).atStartOfDay();

        // 给 key 设固定的绝对过期时间点（不是"多久后过期"）
        // 补上 JVM 默认时区，变成 ZonedDateTime——这一步才把它锚定到地球上的一个真实时刻
        stringRedisTemplate.expireAt(key, Date.from(expireTime.atZone(BUSINESS_ZONE).toInstant()));

        // 8.直接把最新连续天数返回给前端，省掉一次 /user/sign/count 请求
        return Result.ok(countConsecutiveDays(key, dayOfMonth));
    }


    /**
     * 统计用户「本月、截至今天」的连续签到天数。
     * 今天未签到即视为连续中断，返回 0（不会返回"截至昨天"的天数）。
     */
    @Override
    public Result signCount() {
        // 1.获取当前用户
        Long userId = UserHolder.getUser().getId();

        // 2.获取年月（按业务时区，与 sign 保持一致）
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);

        // 3.拼接 key
        String key = signKey(userId, now);

        // 4.获取当日具体天数
        int dayOfMonth = now.getDayOfMonth();

        // 5.统计本月从 1 号到今天、截至今天的连续签到天数
        return Result.ok(countConsecutiveDays(key, dayOfMonth));
    }

    /**
     * 统计 key 对应月份从 1 号到 dayOfMonth 号、截至 dayOfMonth 号的连续签到天数
     */
    private int countConsecutiveDays(String key, int dayOfMonth) {
        List<Long> result = stringRedisTemplate.opsForValue().bitField(
                key,
                BitFieldSubCommands.create()
                        .get(BitFieldSubCommands.BitFieldType.unsigned(dayOfMonth)).valueAt(0)
        );

        if (result == null || result.isEmpty()) {
            return 0;
        }

        Long num = result.get(0);
        if (num == null || num == 0) {
            return 0;
        }

        int cnt = 0;
        while (true) {
            // 取最低位（当天），为 0 说明连续中断
            if ((num & 1) == 0) {
                break;
            }
            cnt++;

            // 右移一位，继续判断前一天
            num >>>= 1;
        }

        return cnt;
    }

    /**
     * 拼接签到 BitMap 的 key：sign:{userId}:{yyyy/MM}
     */
    private String signKey(Long userId, LocalDateTime now) {
        return RedisConstants.USER_SIGN_KEY + userId + now.format(SIGN_KEY_SUFFIX_FORMATTER);
    }
}




