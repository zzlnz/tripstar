package com.zkry.identity.service;

import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zkry.common.core.exception.BizException;
import com.zkry.common.core.exception.CommonErrorCode;
import com.zkry.common.satoken.core.LoginHelper;
import com.zkry.common.satoken.core.LoginUser;
import com.zkry.identity.domain.User;
import com.zkry.identity.dto.AuthDtos.AuthResponse;
import com.zkry.identity.dto.AuthDtos.LoginRequest;
import com.zkry.identity.dto.AuthDtos.RegisterRequest;
import com.zkry.identity.dto.AuthDtos.UserProfileVO;
import com.zkry.identity.mapper.UserMapper;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 用户注册、登录、退出与当前用户信息服务。
 */
@Service
public class AuthService {

    public static final String ROLE_USER = "USER";
    public static final String ROLE_ADMIN = "ADMIN";

    private final UserMapper userMapper;
    private final PasswordHashService passwordHashService;

    public AuthService(UserMapper userMapper, PasswordHashService passwordHashService) {
        this.userMapper = userMapper;
        this.passwordHashService = passwordHashService;
    }

    public AuthResponse login(LoginRequest request) {
        if (request == null || isBlank(request.username()) || isBlank(request.password())) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "请输入用户名和密码");
        }
        String username = request.username().trim();
        User user = userMapper.selectOne(new LambdaQueryWrapper<User>()
            .eq(User::getUsername, username)
            .last("LIMIT 1"));
        if (user == null || !passwordHashService.matches(request.password(), user.getPasswordHash())) {
            throw new BizException(CommonErrorCode.UNAUTHORIZED, "用户名或密码错误");
        }
        if (user.getStatus() != null && user.getStatus() == 0) {
            throw new BizException(CommonErrorCode.FORBIDDEN, "该账号已被禁用");
        }
        return issueToken(user);
    }

    @Transactional(rollbackFor = Exception.class)
    public AuthResponse register(RegisterRequest request) {
        if (request == null || isBlank(request.username()) || isBlank(request.password())) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "用户名和密码不能为空");
        }
        String username = request.username().trim();
        if (username.length() < 3 || username.length() > 32) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "用户名长度需为 3~32 个字符");
        }
        if (request.password().length() < 6) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "密码长度至少 6 位");
        }
        Long exists = userMapper.selectCount(new LambdaQueryWrapper<User>()
            .eq(User::getUsername, username));
        if (exists != null && exists > 0) {
            throw new BizException(CommonErrorCode.BUSINESS_ERROR, "用户名已存在，请更换其他用户名");
        }

        User user = new User();
        user.setUsername(username);
        user.setPasswordHash(passwordHashService.hash(request.password()));
        user.setNickname(isBlank(request.nickname()) ? username : request.nickname().trim());
        user.setPhone(isBlank(request.phone()) ? null : request.phone().trim());
        user.setRole(ROLE_USER);
        user.setStatus(1);
        userMapper.insert(user);
        return issueToken(user);
    }

    public void logout() {
        if (LoginHelper.isLogin()) {
            LoginHelper.logout();
        }
    }

    public UserProfileVO currentProfile() {
        if (!LoginHelper.isLogin()) {
            return null;
        }
        Long userId = LoginHelper.getUserId();
        User user = userMapper.selectById(userId);
        if (user == null) {
            return null;
        }
        return toProfile(user);
    }

    public User findById(Long userId) {
        return userId == null ? null : userMapper.selectById(userId);
    }

    private AuthResponse issueToken(User user) {
        Set<String> roles = resolveRoles(user.getRole());
        Set<String> permissions = ROLE_ADMIN.equalsIgnoreCase(user.getRole())
            ? Set.of("poi:manage", "trip:manage", "order:manage")
            : Set.of("trip:self", "order:self");
        LoginUser loginUser = new LoginUser(user.getId(), user.getUsername(), roles, permissions);
        LoginHelper.login(loginUser);
        return new AuthResponse(
            StpUtil.getTokenName(),
            StpUtil.getTokenValue(),
            toProfile(user)
        );
    }

    private UserProfileVO toProfile(User user) {
        String role = isBlank(user.getRole()) ? ROLE_USER : user.getRole().toUpperCase();
        return new UserProfileVO(
            user.getId(),
            user.getUsername(),
            user.getNickname(),
            role,
            user.getPhone(),
            resolveRoles(role)
        );
    }

    private Set<String> resolveRoles(String role) {
        if (ROLE_ADMIN.equalsIgnoreCase(role)) {
            return Set.of(ROLE_ADMIN, ROLE_USER);
        }
        return Set.of(ROLE_USER);
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
