package com.hmdp.config;

import com.hmdp.interceptor.LoginInterceptor;
import com.hmdp.interceptor.RefreshTokenInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@RequiredArgsConstructor
public class MvcConfig implements WebMvcConfigurer {

    private final StringRedisTemplate stringRedisTemplate;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 登录校验闸门
        registry.addInterceptor(new LoginInterceptor())
                .excludePathPatterns(
                        "/shop/**",
                        "/shop-type/**",
                        // 只放行券列表；建券接口（POST /voucher、/voucher/seckill）需要登录
                        "/voucher/list/**",
                        "/upload/**",
                        "/blog/hot",
                        "/blog/search",
                        // 店铺评价列表：店铺详情页未登录也能看
                        "/blog/of/shop",
                        "/user/code",
                        "/user/login",
                        // 忘记密码重置：未登录用户也要能访问，凭验证码证明手机号归属
                        "/user/password/reset"
                ).order(1);

        // 身份解析 + 续期
        registry.addInterceptor(new RefreshTokenInterceptor(stringRedisTemplate)).order(0);
    }
}




















