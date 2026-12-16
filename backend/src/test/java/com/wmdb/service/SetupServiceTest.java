package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SetupServiceTest {

    @Test
    void adminPasswordMustBeStrong() {
        assertThrows(BusinessException.class, () -> SetupService.validatePasswordStrength(null));
        assertThrows(BusinessException.class, () -> SetupService.validatePasswordStrength("Short1!"));
        assertThrows(BusinessException.class, () -> SetupService.validatePasswordStrength("alllowercaseletters"));
        assertThrows(BusinessException.class, () -> SetupService.validatePasswordStrength("lowercase123456"));
        assertDoesNotThrow(() -> SetupService.validatePasswordStrength("Lowercase123456"));
        assertDoesNotThrow(() -> SetupService.validatePasswordStrength("pacer-admin-2027"));
    }
}
