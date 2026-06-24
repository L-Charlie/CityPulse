package com.hmdp.utils;

import com.hmdp.dto.UserDTO;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * 登录拦截器（Layer 2）
 * <p>
 * 职责：只判断 ThreadLocal 里有没有用户，不碰 Redis。
 * 有 → 放行；无 → 返回 401。
 * </p>
 */
public class LoginInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // 1. 从 ThreadLocal 取用户
        UserDTO user = UserHolder.getUser();

        // 2. 未登录 → 401
        if (user == null) {
            response.setStatus(401);
            return false;
        }

        // 3. 已登录 → 放行
        return true;
    }
}
