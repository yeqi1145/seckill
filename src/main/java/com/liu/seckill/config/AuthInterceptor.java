package com.liu.seckill.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.liu.seckill.common.Result;
import com.liu.seckill.service.TokenService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 登录校验：
 *  /api/admin/** 要带 X-Admin-Token；
 *  其余 /api/** 要带 Authorization: Bearer <token>，验过了把 userId 塞进 request attribute，
 *  业务代码只认这个 userId，不再信任前端自己传的用户参数。
 */
@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {

    public static final String ATTR_USER_ID = "authUserId";

    private final TokenService tokenService;
    private final ObjectMapper objectMapper;

    @Value("${seckill.auth.admin-token:admin-secret-please-change}")
    private String adminToken;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        String path = request.getRequestURI();
        if (path.startsWith("/api/admin/")) {
            String given = request.getHeader("X-Admin-Token");
            if (given == null || !MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8),
                    adminToken.getBytes(StandardCharsets.UTF_8))) {
                reject(response, 403, "没有管理员权限");
                return false;
            }
            return true;
        }
        String header = request.getHeader("Authorization");
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7).trim() : header;
        Long userId = tokenService.verify(token);
        if (userId == null) {
            reject(response, 401, "请先登录");
            return false;
        }
        request.setAttribute(ATTR_USER_ID, userId);
        return true;
    }

    private void reject(HttpServletResponse response, int code, String message) throws IOException {
        response.setStatus(code);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(Result.fail(code, message)));
    }
}
