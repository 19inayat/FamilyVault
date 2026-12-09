package com.familyvault.app

import com.familyvault.app.data.VaultRepository
import com.familyvault.app.security.AppLockManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityLogicTest {
    @Test fun pinFormat() {
        assertTrue(AppLockManager.isValidPinFormat("123456"))
        assertTrue(AppLockManager.isValidPinFormat("123456789012"))
        assertFalse(AppLockManager.isValidPinFormat("12345"))
        assertFalse(AppLockManager.isValidPinFormat("1234567890123"))
        assertFalse(AppLockManager.isValidPinFormat("12a456"))
    }

    @Test fun auditHashIsDeterministicAndChained() {
        val a = VaultRepository.auditHash("GENESIS", 1L, "Owner", "VAULT_UNLOCKED", "SESSION", null, "via biometric")
        val b = VaultRepository.auditHash("GENESIS", 1L, "Owner", "VAULT_UNLOCKED", "SESSION", null, "via biometric")
        assertEquals(a, b)
        assertEquals(64, a.length)
        assertNotEquals(a, VaultRepository.auditHash("GENESIS", 1L, "Owner", "VAULT_UNLOCKED", "SESSION", null, "via PIN"))
        assertNotEquals(a, VaultRepository.auditHash("other", 1L, "Owner", "VAULT_UNLOCKED", "SESSION", null, "via biometric"))
    }
}
