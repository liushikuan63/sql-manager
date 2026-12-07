package com.sqlmanager.common.util;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtUtilTest {

    private static final String RAW_SECRET = "\u5bc6\u94a5-JWT-HS256-\u539f\u59cb-UTF8-\u5b89\u5168\u6d4b\u8bd5-2026";

    @Test
    void signsAndParsesUsingTheRawUtf8SecretBytes() {
        JwtUtil jwtUtil = configuredJwtUtil();

        String token = jwtUtil.generateToken(42L, "operator", "DBA");

        assertTrue(jwtUtil.validateToken(token));
        Claims claims = Jwts.parser()
                .setSigningKey(RAW_SECRET.getBytes(StandardCharsets.UTF_8))
                .parseClaimsJws(token)
                .getBody();
        assertEquals(42L, ((Number) claims.get("userId")).longValue());
        assertEquals("operator", claims.getSubject());
        assertEquals("DBA", claims.get("role", String.class));
    }

    @Test
    void rejectsValidlySignedTokensWithEmptyOrUnknownRoles() {
        JwtUtil jwtUtil = configuredJwtUtil();

        assertFalse(jwtUtil.validateToken(tokenWithRole("")));
        assertFalse(jwtUtil.validateToken(tokenWithRole("GUEST")));
    }

    private JwtUtil configuredJwtUtil() {
        JwtUtil jwtUtil = new JwtUtil();
        ReflectionTestUtils.setField(jwtUtil, "secret", RAW_SECRET);
        ReflectionTestUtils.setField(jwtUtil, "expiration", 60_000L);
        jwtUtil.validateConfiguration();
        return jwtUtil;
    }

    private String tokenWithRole(String role) {
        return Jwts.builder()
                .setSubject("operator")
                .claim("userId", 42L)
                .claim("role", role)
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(SignatureAlgorithm.HS256, RAW_SECRET.getBytes(StandardCharsets.UTF_8))
                .compact();
    }
}
