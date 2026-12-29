package com.elewashy.nexa.feature.downloads.data.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class SegmentRetryPolicyTest {
    @Test fun `numeric Retry-After is clamped to seconds range`() {
        assertEquals(2_000L, SegmentDownloader.parseRetryAfterMillis("2"))
        assertEquals(0L, SegmentDownloader.parseRetryAfterMillis(" 0 "))
        assertEquals(300_000L, SegmentDownloader.parseRetryAfterMillis("99999"))
    }

    @Test fun `HTTP-date Retry-After converts to bounded delta`() {
        val future = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(10))
        val millis = SegmentDownloader.parseRetryAfterMillis(future)!!
        assertTrue("Expected ~10s, got $millis", millis in 8_000L..10_000L)
        val past = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC).minusSeconds(30))
        assertEquals(0L, SegmentDownloader.parseRetryAfterMillis(past))
    }

    @Test fun `out-of-space errors are detected across causes`() {
        assertTrue(DownloadTask.isOutOfSpace(InsufficientStorageException("full")))
        assertTrue(DownloadTask.isOutOfSpace(java.io.IOException("No space left on device")))
        assertTrue(DownloadTask.isOutOfSpace(java.io.IOException("write failed", java.io.IOException("ENOSPC"))))
        assertTrue(DownloadTask.isOutOfSpace(java.io.IOException("EDQUOT: quota")))
        assertTrue(!DownloadTask.isOutOfSpace(java.io.IOException("Connection reset by peer")))
    }

    @Test fun `invalid Retry-After is ignored`() {
        assertNull(SegmentDownloader.parseRetryAfterMillis(null))
        assertNull(SegmentDownloader.parseRetryAfterMillis("  "))
        assertNull(SegmentDownloader.parseRetryAfterMillis("not-a-date"))
    }
}
