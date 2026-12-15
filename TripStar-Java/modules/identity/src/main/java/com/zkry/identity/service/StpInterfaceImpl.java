package com.zkry.identity.service;

import cn.dev33.satoken.stp.StpInterface;
import com.zkry.common.satoken.core.LoginHelper;
import com.zkry.common.satoken.core.LoginUser;
import com.zkry.identity.domain.User;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Sa-Token 权限与角色数据源：优先读会话快照，未命中时回查用户表。
 */
@Component
public class StpInterfaceImpl implements StpInterface {

    private final AuthService authService;

    public StpInterfaceImpl(AuthService authService) {
        this.authService = authService;
    }

    @Override
    public List<String> getPermissionList(Object loginId, String loginType) {
        LoginUser loginUser = LoginHelper.getLoginUser();
        if (loginUser != null && loginUser.permissions() != null) {
            return new ArrayList<>(loginUser.permissions());
        }
        return List.of();
    }

    @Override
    public List<String> getRoleList(Object loginId, String loginType) {
        LoginUser loginUser = LoginHelper.getLoginUser();
        if (loginUser != null && loginUser.roles() != null && !loginUser.roles().isEmpty()) {
            return new ArrayList<>(loginUser.roles());
        }
        if (loginId == null) {
            return List.of();
        }
        try {
            User user = authService.findById(Long.parseLong(String.valueOf(loginId)));
            if (user == null || user.getRole() == null) {
                return List.of();
            }
            if (AuthService.ROLE_ADMIN.equalsIgnoreCase(user.getRole())) {
                return List.of(AuthService.ROLE_ADMIN, AuthService.ROLE_USER);
            }
            return List.of(AuthService.ROLE_USER);
        } catch (NumberFormatException ex) {
            return List.of();
        }
    }
}
