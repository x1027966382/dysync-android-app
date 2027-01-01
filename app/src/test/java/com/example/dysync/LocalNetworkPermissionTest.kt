package com.example.dysync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkPermissionTest {

    @Test
    fun localIpv4Ranges() {
        assertTrue(LocalNetworkPermission.isLocalServerUrl("http://192.168.5.9:10202"))
        assertTrue(LocalNetworkPermission.isLocalServerUrl("http://10.0.0.8:10101"))
        assertTrue(LocalNetworkPermission.isLocalServerUrl("http://172.16.1.2"))
        assertTrue(LocalNetworkPermission.isLocalServerUrl("http://172.31.255.1"))
        assertTrue(LocalNetworkPermission.isLocalServerUrl("http://169.254.1.1"))
        assertTrue(LocalNetworkPermission.isLocalServerUrl("192.168.5.9:10202"))
    }

    @Test
    fun publicAddressesAreNotLocal() {
        assertFalse(LocalNetworkPermission.isLocalServerUrl("http://nas.xiaoxiubo.cn:10202"))
        assertFalse(LocalNetworkPermission.isLocalServerUrl("http://8.8.8.8"))
        assertFalse(LocalNetworkPermission.isLocalServerUrl("http://172.32.0.1"))
        assertFalse(LocalNetworkPermission.isLocalServerUrl("http://192.169.1.1"))
        assertFalse(LocalNetworkPermission.isLocalServerUrl("https://example.com"))
    }

    @Test
    fun localNamesAndIpv6() {
        assertTrue(LocalNetworkPermission.isLocalServerUrl("http://nas.local:10202"))
        assertTrue(LocalNetworkPermission.isLocalServerUrl("http://[fe80::1]:10202"))
        assertTrue(LocalNetworkPermission.isLocalServerUrl("http://[fd00::1]:10202"))
        assertFalse(LocalNetworkPermission.isLocalServerUrl("http://[240e:379::1]:10202"))
    }
}
