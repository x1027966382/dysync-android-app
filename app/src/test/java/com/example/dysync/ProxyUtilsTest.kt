package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyUtilsTest {

    @Test
    fun normalize_addsSchemeAndStripsTrailingSlash() {
        assertEquals("http://192.168.5.9:10101", ProxyUtils.normalizeTargetUrl("192.168.5.9:10101/"))
        assertEquals("http://192.168.5.9:10101", ProxyUtils.normalizeTargetUrl("  http://192.168.5.9:10101/  "))
        assertEquals("https://nas.local:8443/ui", ProxyUtils.normalizeTargetUrl("https://nas.local:8443/ui/"))
    }

    @Test
    fun normalize_emptyFallsBackToDefault() {
        assertEquals(ProxyUtils.DEFAULT_TARGET_URL, ProxyUtils.normalizeTargetUrl("  "))
    }

    @Test
    fun dysyncUri_convertsToHttp() {
        assertEquals(
            "http://192.168.5.9:10101/path",
            ProxyUtils.dysyncUriToHttp("dysync://192.168.5.9:10101/path")
        )
        assertEquals(
            "https://nas.local:8443",
            ProxyUtils.dysyncUriToHttp("dysyncs://nas.local:8443/")
        )
        assertEquals(
            "http://192.168.5.9:10101",
            ProxyUtils.dysyncUriToHttp("http://192.168.5.9:10101")
        )
    }

    @Test
    fun dysyncUri_rejectsGarbage() {
        assertNull(ProxyUtils.dysyncUriToHttp("dysync://"))
        assertNull(ProxyUtils.dysyncUriToHttp("example.com"))
        assertNull(ProxyUtils.dysyncUriToHttp(""))
    }

    @Test
    fun sameHost_ignoresSchemeAndPort() {
        assertTrue(ProxyUtils.isSameHost("http://192.168.5.9:9999/a", "http://192.168.5.9:10101"))
        assertTrue(ProxyUtils.isSameHost("https://NAS.local/login", "http://nas.local:10101"))
        assertFalse(ProxyUtils.isSameHost("http://192.168.5.10:10101", "http://192.168.5.9:10101"))
        assertFalse(ProxyUtils.isSameHost("not a url", "http://192.168.5.9:10101"))
    }

    @Test
    fun hostAndPortValidation() {
        assertTrue(ProxyUtils.isValidHost("192.168.5.9"))
        assertTrue(ProxyUtils.isValidHost("proxy.local"))
        assertFalse(ProxyUtils.isValidHost("http://192.168.5.9"))
        assertFalse(ProxyUtils.isValidHost("192.168.5.9:7890"))
        assertFalse(ProxyUtils.isValidHost(""))
        assertTrue(ProxyUtils.isValidPort(7890))
        assertFalse(ProxyUtils.isValidPort(0))
        assertFalse(ProxyUtils.isValidPort(70000))
    }
}
