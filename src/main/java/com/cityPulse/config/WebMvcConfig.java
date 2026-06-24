package com.cityPulse.config;

import com.cityPulse.utils.LoginInterceptor;
import com.cityPulse.utils.RedisUtils;
import com.cityPulse.utils.RefreshTokenInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.annotation.Resource;

/**
 * MVC 配置 — 注册两层拦截器
 * <p>
 * Layer 1 RefreshTokenInterceptor：拦截所有路径，做 token → UserDTO 注入 + 续期，永远放行。
 * Layer 2 LoginInterceptor：只拦截需要登录的路径，ThreadLocal 为空则返回 401。
 * </p>
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    @Resource
    private RedisUtils redisUtils;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Layer 1: token 刷新注入，拦截所有请求
        registry.addInterceptor(new RefreshTokenInterceptor(redisUtils))
                .addPathPatterns("/**")
                .order(0);

        // Layer 2: 登录校验，只拦截需要认证的路径
        registry.addInterceptor(new LoginInterceptor())
                .addPathPatterns(
                        "/user/me",
                        "/user/logout",
                        "/user/sign/**",
                        "/blog/**",
                        "/voucher/**"
                )
                .excludePathPatterns(
                        "/user/code",
                        "/user/login"
                )
                .order(1);
    }
}
