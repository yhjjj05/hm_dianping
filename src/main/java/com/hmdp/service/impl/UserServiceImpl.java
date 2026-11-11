package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.UUID;
import cn.hutool.core.util.RandomUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.LoginFormDTO;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.User;
import com.hmdp.mapper.UserMapper;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.RegexUtils;
import com.hmdp.utils.SystemConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
@RequiredArgsConstructor
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {

    private final StringRedisTemplate stringRedisTemplate;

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

        // 符合，生成验证码
        String code = RandomUtil.randomNumbers(6);

        // 保存验证码到redis
        stringRedisTemplate.opsForValue().set(RedisConstants.LOGIN_CODE_KEY + phone, code, RedisConstants.LOGIN_CODE_TTL, TimeUnit.MINUTES);

        // 重新发码时重置错误次数
        stringRedisTemplate.delete(RedisConstants.LOGIN_CODE_FAIL_KEY + phone);

        // 发送验证码
        log.debug("发送验证码成功，验证码：{}", code);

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
            user = createUserWithPhone(phone);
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

        // 存储
        stringRedisTemplate.opsForHash().putAll(RedisConstants.LOGIN_USER_KEY + token, map);

        // 设置token有效期
        stringRedisTemplate.expire(RedisConstants.LOGIN_USER_KEY + token, RedisConstants.LOGIN_USER_TTL, TimeUnit.MINUTES);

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
}




































