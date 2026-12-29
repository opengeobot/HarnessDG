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
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/api/v2/auth/login",
            "/api/v2/auth/activate",
            "/api/v2/auth/reset-password",
            "/api/v2/oauth/token",
            "/api/v2/oauth/revoke",
            "/api/v3/auth/login",
            "/api/v3/auth/activate",
            "/api/v3/auth/reset-password",
            "/api/v3/oauth/token",
            "/api/v3/oauth/revoke"
    );

    private final AuthService auth;

    public RbacInterceptor(AuthService auth) {
        this.auth = auth;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**");
    }

    static boolean isSupportedApiUri(String uri) {
        return uri.startsWith("/api/v2/") || uri.equals("/api/v2")
                || uri.startsWith("/api/v3/") || uri.equals("/api/v3")
                || uri.equals("/api/v3/mcp");
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        String uri = req.getRequestURI();
        if (!isSupportedApiUri(uri)) {
            throw new ApiError(401, "LEGACY_AUTH_DISABLED", "旧版访问密钥接口已停用，请使用个人账号通过 /api/v2 或 /api/v3 登录");
        }
        if (PUBLIC_PATHS.contains(uri)) {
            return true;
        }
        String authHeader = req.getHeader("Authorization");
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String token = authHeader.substring(7).strip();
            var resolved = AuthService.isAccessTokenFormat(token)
                    ? auth.resolveAccessToken(token)
                    : auth.resolveOAuthAccess(token);
            if (resolved.isPresent()) {
                Principal p = resolved.get();
                if ("SHARE".equals(p.actorType())) {
                    if (!uri.startsWith("/api/v3/shares/")) {
                        throw new ApiError(403, "SCOPE_DENIED", "分享令牌仅限访问 /api/v3/shares/ 接口");
                    }
                    // Support dual-auth LOGIN_REQUIRED via session cookie or X-User-Authorization header
                    Principal userPrincipal = resolveSecondaryUser(req);
                    if (userPrincipal != null) {
                        p = new Principal(
                                userPrincipal.userId(), userPrincipal.username(), userPrincipal.displayName(),
                                false, "SHARE", p.sessionOrTokenId(), "", p.tokenWorkspaceId(),
                                p.scopes(), "SHARE", p.actorTokenId(), p.boundDatasetId(),
                                p.boundShareViewId(), p.boundBranchId()
                        );
                    }
                } else if ("CONTRIB".equals(p.actorType())) {
                    if (!uri.startsWith("/api/v3/contrib/")) {
                        throw new ApiError(403, "SCOPE_DENIED", "投稿令牌仅限访问 /api/v3/contrib/ 接口");
                    }
                }
                req.setAttribute(Principal.ATTR, p);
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

    private Principal resolveSecondaryUser(HttpServletRequest req) {
        String userAuth = req.getHeader("X-User-Authorization");
        if (userAuth != null && userAuth.startsWith("Bearer ")) {
            String raw = userAuth.substring(7).strip();
            var opt = AuthService.isAccessTokenFormat(raw)
                    ? auth.resolveAccessToken(raw)
                    : auth.resolveOAuthAccess(raw);
            if (opt.isPresent() && opt.get().userId() > 0) {
                return opt.get();
            }
        }
        String sessionCookie = readCookie(req, AuthService.SESSION_COOKIE);
        if (sessionCookie != null) {
            var web = auth.resolveSession(sessionCookie);
            if (web.isPresent() && web.get().userId() > 0) {
                return web.get();
            }
        }
        return null;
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
