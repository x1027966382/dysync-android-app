package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoQualityTest {
    // 小米15 竖屏 1200x2670
    private val sw = 1200
    private val sh = 2670

    @Test
    fun smartZoomsPortraitNearScreen() {
        // 9:16 源裁切约 20%，智能铺满
        assertTrue(VideoQuality.shouldZoom(ResizePolicy.SMART, 1080, 1920, sw, sh))
    }

    @Test
    fun smartFitsSquareAndLandscape() {
        assertFalse(VideoQuality.shouldZoom(ResizePolicy.SMART, 1080, 1080, sw, sh))
        assertFalse(VideoQuality.shouldZoom(ResizePolicy.SMART, 1920, 1080, sw, sh))
        assertFalse(VideoQuality.shouldZoom(ResizePolicy.SMART, 1080, 1350, sw, sh))
    }

    @Test
    fun fillAndFitOverride() {
        assertTrue(VideoQuality.shouldZoom(ResizePolicy.FILL, 1920, 1080, sw, sh))
        assertFalse(VideoQuality.shouldZoom(ResizePolicy.FIT, 1080, 1920, sw, sh))
        assertFalse(VideoQuality.shouldZoom(ResizePolicy.SMART, 0, 0, sw, sh))
    }

    @Test
    fun resizePolicyFromPref() {
        assertEquals(ResizePolicy.FILL, ResizePolicy.fromPref("fill"))
        assertEquals(ResizePolicy.SMART, ResizePolicy.fromPref(null))
        assertEquals(ResizePolicy.SMART, ResizePolicy.fromPref("bogus"))
    }

    @Test
    fun decoderErrorCodes() {
        assertTrue(VideoQuality.isDecoderErrorCode(4001))
        assertTrue(VideoQuality.isDecoderErrorCode(4005))
        assertFalse(VideoQuality.isDecoderErrorCode(2000))
        assertFalse(VideoQuality.isDecoderErrorCode(1000))
    }

    @Test
    fun diagnosticsLine() {
        val d = VideoDiagnostics(1080, 1920, 2_500_000, "avc1.640028", 30f, "c2.qti.avc.decoder")
        assertEquals("1080x1920 · 30fps · 2.5 Mbps · avc1.640028 · c2.qti.avc.decoder", d.formatLine())
        assertEquals("未知", VideoQuality.bitrateText(0))
        assertEquals("800 kbps", VideoQuality.bitrateText(800_000))
    }
}
