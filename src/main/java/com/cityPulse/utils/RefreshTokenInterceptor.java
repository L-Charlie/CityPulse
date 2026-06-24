package com.cityPulse.utils;

import cn.hutool.json.JSONUtil;
import com.cityPulse.dto.UserDTO;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import static com.cityPulse.utils.RedisConstants.LOGIN_USER_KEY;
import static com.cityPulse.utils.RedisConstants.LOGIN_USER_TTL;

/**
 * Token 刷新拦截器（Layer 1）
 * <p>
 * 职责：从请求头取出 token → 查 Redis → 注入 ThreadLocal → 续期 TTL。
 * 永远放行（return true），只做注入，不做认证判断。
 * </p>
 */
public class RefreshTokenInterceptor implements HandlerInterceptor {

    private final RedisUtils redisUtils;

    public RefreshTokenInterceptor(RedisUtils redisUtils) {
        this.redisUtils = redisUtils;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // 1. 取 Header 中的 token
        String token = request.getHeader("authorization");
        if (token == null) {
            return true;  // 没 token 不拦，交给 LoginInterceptor 判断
        }

        // 2. 查 Redis
        String json = redisUtils.getRaw(LOGIN_USER_KEY + token);
        if (json == null) {
            return true;  // token 过期或无效，不拦
        }

        // 3. 反序列化 → 注入 ThreadLocal
        UserDTO userDTO = JSONUtil.toBean(json, UserDTO.class);
        UserHolder.saveUser(userDTO);

        // 4. 续期 TTL
        redisUtils.expire(LOGIN_USER_KEY + token, LOGIN_USER_TTL);

        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        // 请求结束，清理 ThreadLocal
        UserHolder.removeUser();
    }
}
