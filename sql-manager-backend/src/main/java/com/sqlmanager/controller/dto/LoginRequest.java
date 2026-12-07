package com.sqlmanager.controller.dto;

import javax.validation.constraints.AssertTrue;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Size;
import java.nio.charset.StandardCharsets;

/** Bounded login payload compatible with the user table and BCrypt input limit. */
public class LoginRequest {

    private static final int MAX_USERNAME_LENGTH = 64;
    private static final int MAX_PASSWORD_UTF8_BYTES = 72;

    @NotBlank(message = "{validation.username.required}")
    @Size(max = MAX_USERNAME_LENGTH, message = "{validation.username.max}")
    private String username;

    @NotBlank(message = "{validation.password.required}")
    @Size(max = MAX_PASSWORD_UTF8_BYTES, message = "{validation.password.max}")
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

    @AssertTrue(message = "{validation.password.bytes}")
    public boolean isPasswordWithinBcryptByteLimit() {
        return password == null || password.getBytes(StandardCharsets.UTF_8).length <= MAX_PASSWORD_UTF8_BYTES;
    }
}
