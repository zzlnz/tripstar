package com.zkry.identity.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PasswordHashServiceTest {

    private final PasswordHashService service = new PasswordHashService();

    @Test
    void hashAndMatchShouldWorkWithRandomSalt() {
        String h1 = service.hash("123456");
        String h2 = service.hash("123456");

        assertNotEquals(h1, h2);
        assertTrue(service.matches("123456", h1));
        assertTrue(service.matches("123456", h2));
        assertFalse(service.matches("wrongpass", h1));
    }
}
