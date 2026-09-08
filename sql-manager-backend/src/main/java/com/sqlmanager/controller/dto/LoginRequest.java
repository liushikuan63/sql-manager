package com.sqlmanager.controller.dto;

import javax.validation.constraints.AssertTrue;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Size;
import java.nio.charset.StandardCharsets;

/** Bounded login payload compatible with the user table and BCrypt input limit. */
public class LoginRequest {

    private static final int MAX_USERNAME_LENGTH = 64;
    private static final int MAX_PASSWORD_UTF8_BYTES = 72;

    @NotBlank(message = "用户名不能为空")
    @Size(max = MAX_USERNAME_LENGTH, message = "用户名长度不能超过64个字符")
    private String username;

    @NotBlank(message = "密码不能为空")
    @Size(max = MAX_PASSWORD_UTF8_BYTES, message = "密码长度不能超过72个字符")
    private String password;

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    @AssertTrue(message = "密码长度不能超过72个UTF-8字节")
    public boolean isPasswordWithinBcryptByteLimit() {
        return password == null || password.getBytes(StandardCharsets.UTF_8).length <= MAX_PASSWORD_UTF8_BYTES;
    }
}
