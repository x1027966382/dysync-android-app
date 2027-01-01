package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerAddressUtilsTest {

    @Test
    fun normalize_addsSchemeAndStripsTrailingSlash() {
        assertEquals("http://192.168.5.9:10101", ServerAddressUtils.normalizeTargetUrl("192.168.5.9:10101/"))
        assertEquals("http://192.168.5.9:10101", ServerAddressUtils.normalizeTargetUrl("  http://192.168.5.9:10101/  "))
        assertEquals("https://nas.local:8443/ui", ServerAddressUtils.normalizeTargetUrl("https://nas.local:8443/ui/"))
    }

    @Test
    fun normalize_emptyFallsBackToDefault() {
        assertEquals(ServerAddressUtils.DEFAULT_TARGET_URL, ServerAddressUtils.normalizeTargetUrl("  "))
    }

    @Test
    fun dysyncUri_convertsToHttp() {
        assertEquals(
            "http://192.168.5.9:10101/path",
            ServerAddressUtils.dysyncUriToHttp("dysync://192.168.5.9:10101/path")
        )
        assertEquals(
            "https://nas.local:8443",
            ServerAddressUtils.dysyncUriToHttp("dysyncs://nas.local:8443/")
        )
        assertEquals(
            "http://192.168.5.9:10101",
            ServerAddressUtils.dysyncUriToHttp("http://192.168.5.9:10101")
        )
    }

    @Test
    fun dysyncUri_rejectsGarbage() {
        assertNull(ServerAddressUtils.dysyncUriToHttp("dysync://"))
        assertNull(ServerAddressUtils.dysyncUriToHttp("example.com"))
        assertNull(ServerAddressUtils.dysyncUriToHttp(""))
    }

    @Test
    fun sameHost_ignoresSchemeAndPort() {
        assertTrue(ServerAddressUtils.isSameHost("http://192.168.5.9:9999/a", "http://192.168.5.9:10101"))
        assertTrue(ServerAddressUtils.isSameHost("https://NAS.local/login", "http://nas.local:10101"))
        assertFalse(ServerAddressUtils.isSameHost("http://192.168.5.10:10101", "http://192.168.5.9:10101"))
        assertFalse(ServerAddressUtils.isSameHost("not a url", "http://192.168.5.9:10101"))
    }

}
