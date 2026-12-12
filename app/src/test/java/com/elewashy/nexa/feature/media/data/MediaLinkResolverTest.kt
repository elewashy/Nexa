package com.elewashy.nexa.feature.media.data

import com.elewashy.nexa.core.network.HttpClientProvider
import com.elewashy.nexa.feature.media.domain.model.MediaPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaLinkResolverTest {

    private val resolver = MediaLinkResolver(HttpClientProvider())

    @Test
    fun `instagram share links need resolution, post links do not`() {
        assertTrue(resolver.needsResolution("https://www.instagram.com/share/reel/BAabc123/"))
        assertTrue(resolver.needsResolution("https://www.instagram.com/share/BAabc123"))
        assertFalse(resolver.needsResolution("https://www.instagram.com/p/CxYz123/"))
    }

    @Test
    fun `known platform canonical urls skip resolution`() {
        assertFalse(resolver.needsResolution("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(resolver.needsResolution("https://youtu.be/dQw4w9WgXcQ"))
        assertFalse(resolver.needsResolution("https://www.instagram.com/reel/CxYz123/"))
        assertFalse(resolver.needsResolution("https://www.tiktok.com/@user/video/7300000000000000000"))
        assertFalse(resolver.needsResolution("https://www.facebook.com/watch/?v=123"))
        assertFalse(resolver.needsResolution("https://twitter.com/user/status/123"))
    }

    @Test
    fun `threads share links need resolution, post links do not`() {
        assertTrue(resolver.needsResolution("https://www.threads.net/@user/share/AbCdEf/"))
        assertTrue(resolver.needsResolution("https://www.threads.com/@user/share/AbCdEf/"))
        assertFalse(resolver.needsResolution("https://www.threads.net/@user/post/CxYz123/"))
        assertFalse(resolver.needsResolution("https://www.threads.net/@user/post/CxYz123/?foo=bar"))
    }

    @Test
    fun `unknown hosts need resolution only when they pass the probe gate`() {
        assertTrue(resolver.needsResolution("https://t.co/abc123"))
        assertTrue(resolver.needsResolution("https://bit.ly/xyz"))
        assertFalse(resolver.needsResolution("not a url at all"))
        assertFalse(resolver.needsResolution("https://localhost/share"))
        assertFalse(resolver.needsResolution("https://192.168.1.10/video.mp4"))
        assertFalse(resolver.needsResolution("https://[2001:db8::1]/video.mp4"))
    }

    @Test
    fun `probe candidate accepts dotted non-ip hosts and enforces max length`() {
        assertTrue(resolver.isProbeCandidate("https://t.co/abc123"))
        assertTrue(resolver.isProbeCandidate("https://short.link.example.com/a/b"))
        assertTrue(resolver.isProbeCandidate("https://123.example.com/x"))

        val base = "https://t.co/"
        val exact = base + "a".repeat(2048 - base.length)
        assertEquals(2048, exact.length)
        assertTrue(resolver.isProbeCandidate(exact))
        assertFalse(resolver.isProbeCandidate(exact + "a"))
    }

    @Test
    fun `probe candidate rejects dotless, ip-literal, and malformed urls`() {
        assertFalse(resolver.isProbeCandidate("https://localhost/x"))
        assertFalse(resolver.isProbeCandidate("https://intranet/media"))
        assertFalse(resolver.isProbeCandidate("https://192.168.0.1/x"))
        assertFalse(resolver.isProbeCandidate("https://10.0.0.5:8080/video.mp4"))
        assertFalse(resolver.isProbeCandidate("https://[2001:db8::1]/x"))
        assertFalse(resolver.isProbeCandidate("https://[::1]:8080/x"))
        assertFalse(resolver.isProbeCandidate(""))
        assertFalse(resolver.isProbeCandidate("not a url"))
        assertFalse(resolver.isProbeCandidate("://broken"))
    }

    @Test
    fun `platform detector extracts first url and classifies hosts`() {
        assertEquals(
            "https://youtu.be/abc123",
            MediaPlatformDetector.extractFirstUrl("Check this out: https://youtu.be/abc123."),
        )
        assertEquals(MediaPlatform.YOUTUBE, MediaPlatformDetector.detect("https://youtu.be/abc123"))
        assertEquals(MediaPlatform.TWITTER, MediaPlatformDetector.detect("https://x.com/u/status/1"))
        assertEquals(MediaPlatform.VIDEO, MediaPlatformDetector.detect("not a url"))
    }
}
