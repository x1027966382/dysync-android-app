package com.example.dysync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecureTokenTest {
    @Test
    fun encryptedFormatDetected() {
        assertTrue(SecureToken.isEncrypted("v1:aXY=:Y2lwaGVy"))
    }

    @Test
    fun plaintextLegacyTokenNotEncrypted() {
        assertFalse(SecureToken.isEncrypted("eyJhbGciOiJIUzI1NiJ9.payload.sig"))
        assertFalse(SecureToken.isEncrypted(null))
        assertFalse(SecureToken.isEncrypted(""))
        assertFalse(SecureToken.isEncrypted("v1:onlyonepart"))
        assertFalse(SecureToken.isEncrypted("v1::"))
    }
}
