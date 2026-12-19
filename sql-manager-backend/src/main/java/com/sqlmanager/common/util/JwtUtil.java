package com.sqlmanager.common.util;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * JWT 工具类
 * - 生成 Token（包含 userId、username、role、tokenVersion）
 * - 解析 Token
 * - 校验是否过期
 */
@Component
public class JwtUtil {

    private static final Set<String> ROLES = new HashSet<>(Arrays.asList("ADMIN", "DBA", "VIEWER"));

    @Value("${jwt.secret}")
    private String secret;

    @Value("${jwt.expiration}")
    private long expiration;

    private byte[] signingKey;

    /** Refuse to issue tokens with a placeholder or undersized HMAC key. */
    @PostConstruct
    public void validateConfiguration() {
        if (secret == null || secret.trim().isEmpty()) {
            throw new IllegalStateException("JWT_SECRET 不能为空");
        }
        signingKey = secret.getBytes(StandardCharsets.UTF_8);
        if (signingKey.length < 32) {
            throw new IllegalStateException("JWT_SECRET 必须至少包含 32 个 UTF-8 字节");
        }
        if (expiration <= 0) {
            throw new IllegalStateException("jwt.expiration 必须为正数");
        }
    }

    /**
     * 生成 JWT Token（兼容默认 tokenVersion = 0）
     */
    public String generateToken(Long userId, String username, String role) {
        return generateToken(userId, username, role, 0);
    }

    /**
     * 生成携带 tokenVersion 的 JWT Token
     */
    public String generateToken(Long userId, String username, String role, int tokenVersion) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", userId);
        claims.put("username", username);
        claims.put("role", role);
        claims.put("tokenVersion", tokenVersion);

        return Jwts.builder()
                .setClaims(claims)
                .setSubject(username)
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + expiration))
                .signWith(SignatureAlgorithm.HS256, signingKey)
                .compact();
    }

    /**
     * 解析 Token，返回 Claims
     */
    public Claims parseToken(String token) {
        return Jwts.parser()
                .setSigningKey(signingKey)
                .parseClaimsJws(token)
                .getBody();
    }

    /**
     * 校验 Token 是否有效且未过期
     */
    public boolean validateToken(String token) {
        try {
            Claims claims = parseToken(token);
            Object userId = claims.get("userId");
            String username = claims.getSubject();
            String role = claims.get("role", String.class);
            return !claims.getExpiration().before(new Date())
                    && userId instanceof Number
                    && ((Number) userId).longValue() > 0
                    && username != null && !username.trim().isEmpty()
                    && ROLES.contains(role);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 从 Token 中获取用户名
     */
    public String getUsernameFromToken(String token) {
        return parseToken(token).getSubject();
    }

    /**
     * 从 Token 中获取用户ID
     */
    public Long getUserIdFromToken(String token) {
        Object userId = parseToken(token).get("userId");
        return userId instanceof Number ? ((Number) userId).longValue() : null;
    }

    /**
     * 从 Token 中获取角色
     */
    public String getRoleFromToken(String token) {
        return (String) parseToken(token).get("role");
    }
}
