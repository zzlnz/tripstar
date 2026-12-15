package com.zkry.api.auth;

import com.zkry.common.core.domain.R;
import com.zkry.identity.dto.AuthDtos.AuthResponse;
import com.zkry.identity.dto.AuthDtos.LoginRequest;
import com.zkry.identity.dto.AuthDtos.RegisterRequest;
import com.zkry.identity.dto.AuthDtos.UserProfileVO;
import com.zkry.identity.service.AuthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户认证接口（基于 Sa-Token + MySQL t_user）。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public R<AuthResponse> login(@RequestBody LoginRequest request) {
        return R.ok(authService.login(request));
    }

    @PostMapping("/register")
    public R<AuthResponse> register(@RequestBody RegisterRequest request) {
        return R.ok(authService.register(request));
    }

    @PostMapping("/logout")
    public R<Void> logout() {
        authService.logout();
        return R.ok();
    }

    @GetMapping("/me")
    public R<UserProfileVO> me() {
        return R.ok(authService.currentProfile());
    }
}
