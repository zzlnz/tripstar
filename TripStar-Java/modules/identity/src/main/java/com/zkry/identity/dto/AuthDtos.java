package com.zkry.identity.dto;

import java.util.Set;

public final class AuthDtos {

    private AuthDtos() {
    }

    public record LoginRequest(String username, String password) {
    }

    public record RegisterRequest(String username, String password, String nickname, String phone) {
    }

    public record UserProfileVO(
        Long userId,
        String username,
        String nickname,
        String role,
        String phone,
        Set<String> roles
    ) {
    }

    public record AuthResponse(
        String tokenName,
        String tokenValue,
        UserProfileVO user
    ) {
    }
}
