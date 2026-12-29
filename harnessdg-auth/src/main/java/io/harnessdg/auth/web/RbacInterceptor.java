package io.harnessdg.auth.web;

import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import jakarta.servlet.http.*;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;

@Component
public class RbacInterceptor implements HandlerInterceptor, WebMvcConfigurer {
    private static final Set<String> PUBLIC_V2 = Set.of(
            "/api/v2/auth/login",
            "/api/v2/auth/activate",
            "/api/v2/auth/reset-password",
            "/api/v2/oauth/token",
            "/api/v2/oauth/revoke"
    );

    private final AuthService auth;

    public RbacInterceptor(AuthService auth) {
        this.auth = auth;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        String uri = req.getRequestURI();
        if (!uri.startsWith("/api/v2/") && !uri.equals("/api/v2")) {
            throw new ApiError(401, "LEGACY_AUTH_DISABLED", "旧版访问密钥接口已停用，请使用个人账号通过 /api/v2 登录");
        }
        if (PUBLIC_V2.contains(uri)) {
            return true;
        }
        String authHeader = req.getHeader("Authorization");
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String token = authHeader.substring(7).strip();
            var sdk = auth.resolveOAuthAccess(token);
            if (sdk.isPresent()) {
                req.setAttribute(Principal.ATTR, sdk.get());
                return true;
            }
            throw new ApiError(401, "UNAUTHORIZED", "客户端访问凭据无效或已过期，请重新登录");
        }
        String sessionCookie = readCookie(req, AuthService.SESSION_COOKIE);
        if (sessionCookie != null) {
            var web = auth.resolveSession(sessionCookie);
            if (web.isPresent()) {
                Principal p = web.get();
                String method = req.getMethod();
                if (!Set.of("GET", "HEAD", "OPTIONS").contains(method)) {
                    String csrfHeader = req.getHeader("X-CSRF-Token");
                    if (!AuthService.constantEquals(p.csrfToken(), csrfHeader)) {
                        throw new ApiError(403, "CSRF_INVALID", "跨站请求校验失败，请刷新页面后重试");
                    }
                }
                req.setAttribute(Principal.ATTR, p);
                return true;
            }
        }
        throw new ApiError(401, "UNAUTHORIZED", "请先登录后再访问");
    }

    public static String readCookie(HttpServletRequest req, String name) {
        Cookie[] cookies = req.getCookies();
        if (cookies == null) return null;
        for (Cookie c : cookies) {
            if (name.equals(c.getName())) return c.getValue();
        }
        return null;
    }
}
