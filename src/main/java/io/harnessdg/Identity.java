package io.harnessdg;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.security.MessageDigest;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;

record Actor(String name, String role) {
    boolean reader() { return role.equals("reader"); }

    void require(String expected) {
        if (!role.equals(expected)) throw new ApiError(403, "当前角色没有该操作权限");
    }
}

@Component
class Identity implements HandlerInterceptor, WebMvcConfigurer {
    private final Map<String,Actor> tokens = new HashMap<>();

    Identity(@Value("${dg.keys}") String keys) {
        Set<String> names = new HashSet<>();
        for (String entry : keys.split(",")) {
            String[] part = entry.strip().split(":");
            if (part.length != 3 || !part[0].matches("[A-Za-z0-9_-]{1,48}")
                    || !names.add(part[0]) || !Set.of("editor","reviewer","reader").contains(part[1])
                    || !part[2].matches("[A-Za-z0-9_-]{20,128}")
                    || tokens.put(part[2], new Actor(part[0], part[1])) != null)
                throw new IllegalArgumentException("DG_KEYS 配置无效，检查账号名、角色、密钥长度及唯一性");
        }
    }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**");
    }

    @Override public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        res.setHeader("Cache-Control", "no-store");
        res.setHeader("X-Content-Type-Options", "nosniff");
        String value = req.getHeader("Authorization");
        if (value != null && value.startsWith("Bearer ")) {
            byte[] key = value.substring(7).getBytes(UTF_8);
            for (var token : tokens.entrySet()) {
                if (MessageDigest.isEqual(key, token.getKey().getBytes(UTF_8))) {
                    req.setAttribute("actor", token.getValue());
                    return true;
                }
            }
        }
        throw new ApiError(401, "访问密钥无效，请重新输入");
    }
}
