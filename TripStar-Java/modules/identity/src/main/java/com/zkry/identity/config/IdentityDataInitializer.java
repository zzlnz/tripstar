package com.zkry.identity.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zkry.identity.domain.User;
import com.zkry.identity.mapper.UserMapper;
import com.zkry.identity.service.AuthService;
import com.zkry.identity.service.PasswordHashService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时确保演示账号存在（幂等初始化）：
 * - 普通游客：demo / 123456
 * - 系统管理员：admin / admin123
 */
@Component
public class IdentityDataInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(IdentityDataInitializer.class);

    private final UserMapper userMapper;
    private final PasswordHashService passwordHashService;

    public IdentityDataInitializer(UserMapper userMapper, PasswordHashService passwordHashService) {
        this.userMapper = userMapper;
        this.passwordHashService = passwordHashService;
    }

    @Override
    public void run(ApplicationArguments args) {
        ensureUser(1L, "demo", "123456", "演示游客", AuthService.ROLE_USER, "13800138000");
        ensureUser(2L, "admin", "admin123", "系统管理员", AuthService.ROLE_ADMIN, "13900139000");
    }

    private void ensureUser(
        Long fixedId,
        String username,
        String rawPassword,
        String nickname,
        String role,
        String phone
    ) {
        try {
            Long count = userMapper.selectCount(new LambdaQueryWrapper<User>()
                .eq(User::getUsername, username));
            if (count != null && count > 0) {
                return;
            }
            User user = new User();
            user.setId(fixedId);
            user.setUsername(username);
            user.setPasswordHash(passwordHashService.hash(rawPassword));
            user.setNickname(nickname);
            user.setRole(role);
            user.setPhone(phone);
            user.setStatus(1);
            userMapper.insert(user);
            log.info("[Identity] 已初始化演示账号 username={} role={}", username, role);
        } catch (Exception ex) {
            log.warn("[Identity] 初始化演示账号跳过 username={} reason={}", username, ex.getMessage());
        }
    }
}
