package com.sqlmanager.controller;

import com.sqlmanager.common.result.Result;
import com.sqlmanager.entity.SysUser;
import com.sqlmanager.mapper.SysUserMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthUserInfoTest {
    @ParameterizedTest
    @ValueSource(strings = {"ADMIN", "VIEWER"})
    void roleChangeRequiresANewTokenBeforeIdentityIsRestored(String tokenRole) throws Exception {
        org.springframework.test.web.servlet.MockMvc mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(controller(active("DBA"))).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/auth/userinfo")
                        .requestAttr("userId", 1L).requestAttr("role", tokenRole))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value(401))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.messageKey").value("auth.user.changed"));
    }
    @ParameterizedTest
    @ValueSource(strings = {"ADMIN", "DBA", "VIEWER"})
    void restoresCurrentActiveUserWithoutReturningCredentials(String role) {
        SysUser user = active(role);
        Result<java.util.Map<String, Object>> result = controller(user).getUserInfo(1L);
        assertEquals(0, result.getCode());
        assertEquals(1L, result.getData().get("userId"));
        assertEquals(role, result.getData().get("role"));
        assertFalse(result.getData().containsKey("password"));
    }

    @Test
    void disabledAccountCannotRestoreAnOperatingIdentity() {
        SysUser user = active("ADMIN");
        user.setStatus(0);
        assertUnavailable(controller(user).getUserInfo(1L));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "ROOT", "admin"})
    void invalidRoleCannotRestoreAnOperatingIdentity(String role) {
        assertUnavailable(controller(active(role)).getUserInfo(1L));
    }

    @Test
    void removedAccountKeepsTheExistingNotFoundContract() {
        assertEquals(404, controller(null).getUserInfo(1L).getCode());
    }

    private void assertUnavailable(Result<?> result) {
        assertEquals(401, result.getCode());
        assertEquals("auth.user.unavailable", result.getMessageKey());
        assertNull(result.getData());
    }

    private SysUser active(String role) {
        SysUser user = new SysUser();
        user.setId(1L);
        user.setUsername("synthetic");
        user.setPassword("must-not-be-returned");
        user.setStatus(1);
        user.setRole(role);
        return user;
    }

    private AuthController controller(SysUser user) {
        SysUserMapper mapper = mock(SysUserMapper.class);
        when(mapper.selectById(1L)).thenReturn(user);
        AuthController controller = new AuthController();
        ReflectionTestUtils.setField(controller, "userMapper", mapper);
        return controller;
    }
}
