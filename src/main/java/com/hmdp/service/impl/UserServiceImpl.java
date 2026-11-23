package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.UUID;
import cn.hutool.core.util.DesensitizedUtil;
import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.LoginFormDTO;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.dto.UserProfileUpdateDTO;
import com.hmdp.entity.User;
import com.hmdp.entity.UserInfo;
import com.hmdp.mapper.UserMapper;
import com.hmdp.service.IUserInfoService;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.RegexUtils;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
@RequiredArgsConstructor
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {

    private final StringRedisTemplate stringRedisTemplate;

    private final IUserInfoService userInfoService;

    /**
     * 是否在日志中输出验证码明文，仅开发环境开启（见 application-dev.yaml）
     */
    @Value("${hmdp.login.code-log-enabled:false}")
    private boolean codeLogEnabled;

    /**
     * 校验并消费验证码，同时统计错误次数。
     * KEYS[1]：验证码 key；KEYS[2]：错误次数 key
     * ARGV[1]：用户输入的验证码；ARGV[2]：最大错误次数；ARGV[3]：错误次数 key 的兜底 TTL（秒）
     * 返回：0 验证码不存在；1 校验通过并删除；-1 验证码错误；-2 错误次数过多，验证码已作废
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

        // 校验验证码：匹配则原子删除，保证只能用一次；错误次数过多则作废验证码
        String code = loginForm.getCode();
        Long verifyResult = stringRedisTemplate.execute(
                VERIFY_CODE_SCRIPT,
                Arrays.asList(
                        RedisConstants.LOGIN_CODE_KEY + phone,
                        RedisConstants.LOGIN_CODE_FAIL_KEY + phone),
                code == null ? "" : code,
                String.valueOf(RedisConstants.LOGIN_CODE_MAX_FAIL),
                String.valueOf(RedisConstants.LOGIN_CODE_TTL * 60));

        if (verifyResult == null || verifyResult != 1L) {
            if (verifyResult != null && verifyResult == -2L) {
                return Result.fail("验证码错误次数过多，请重新获取");
            }

            // 放回0或-1，验证码不存在/已过期/已作废 或 验证码错误，但次数未满5
            return Result.fail("验证码错误");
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

        return Result.ok(BeanUtil.copyProperties(user, UserDTO.class));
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
}




































