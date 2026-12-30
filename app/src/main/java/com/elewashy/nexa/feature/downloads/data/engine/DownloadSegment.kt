package com.elewashy.nexa.feature.downloads.data.engine

import java.io.Closeable

/** One worker owns each fixed byte interval. Per-segment digestLock avoids cross-worker contention. */
data class DownloadSegment(
    val id: Int,
    val startByte: Long,
    @Volatile var endByte: Long,
    @Volatile var downloadedBytes: Long = 0,
    @Volatile var status: SegmentStatus = SegmentStatus.PENDING,
) : Closeable {
    internal val digestLock = Any()
    // Lazily allocated on first byte written (or restored) so placeholder/planned/completed
    // segments never allocate native BLAKE3 hashers unnecessarily.
    private var hasher: SegmentHasher? = null
    private var checksumBytes = -1L
    private var cachedChecksum: String? = null
    private var stealCount = 0
    @Volatile internal var startedNanos: Long = 0L

    internal fun markStarted(nowNanos: Long = System.nanoTime()) {
        if (startedNanos == 0L) startedNanos = nowNanos
    }

    internal fun estimatedRemainingMillis(nowNanos: Long = System.nanoTime()): Long {
        val started = startedNanos
        if (started <= 0L || endByte == Long.MAX_VALUE) return 0L
        val elapsedNanos = nowNanos - started
        val rem = remainingBytes
        if (rem <= 0L) return 0L
        val done = downloadedBytes
        if (done <= 0L) {
            return if (elapsedNanos >= STALLED_DONOR_THRESHOLD_NANOS) Long.MAX_VALUE else 0L
        }
        if (elapsedNanos < MIN_RATE_SAMPLE_NANOS) return 0L
        val rateBytesPerSec = done.toDouble() * 1_000_000_000.0 / elapsedNanos
        if (rateBytesPerSec <= 0.0) return Long.MAX_VALUE
        return (rem.toDouble() * 1_000.0 / rateBytesPerSec).toLong()
    }

    /**
     * Atomically shrinks this active segment's [endByte] by splitting off its trailing half for an
     * idle worker to steal. Because [minDonorRemainingBytes] is much larger than the maximum single
     * read buffer (128 KiB), an in-flight read on this donor can never cross into the stolen range.
     */
    internal fun splitTailHalf(
        nextId: Int,
        minDonorRemainingBytes: Long = MIN_STEAL_DONOR_REMAINING_BYTES,
        maxSteals: Int = MAX_STEALS_PER_SEGMENT,
        alignmentBytes: Long = STEAL_ALIGNMENT_BYTES,
    ): DownloadSegment? = synchronized(digestLock) {
        if (status != SegmentStatus.DOWNLOADING || endByte == Long.MAX_VALUE || stealCount >= maxSteals) {
            return null
        }
        val currentOff = startByte + downloadedBytes
        val remaining = endByte - currentOff + 1L
        if (remaining < minDonorRemainingBytes) return null
        val rawHalf = remaining / 2L
        val donorKeep = ((rawHalf + alignmentBytes - 1L) / alignmentBytes) * alignmentBytes
        if (donorKeep <= 0L || donorKeep >= remaining) return null
        val stolenStart = currentOff + donorKeep
        val oldEnd = endByte
        if (stolenStart > oldEnd) return null
        endByte = stolenStart - 1L
        stealCount++
        DownloadSegment(id = nextId, startByte = stolenStart, endByte = oldEnd)
    }

    internal fun updateDigestAndAdvance(buffer: java.nio.ByteBuffer, count: Int) {
        synchronized(digestLock) {
            val active = hasher ?: SegmentHasher.createDefault().also { hasher = it }
            active.update(buffer)
            downloadedBytes += count
        }
    }

    /**
     * Extends a completed probe segment to cover the full remaining file on a single-stream
     * transfer, reusing its live hasher instead of allocating a second segment and native handle.
     */
    internal fun extendEndByte(newEndByte: Long) {
        synchronized(digestLock) {
            require(newEndByte >= endByte) { "Cannot shrink segment via extendEndByte: $newEndByte < $endByte" }
            endByte = newEndByte
            status = SegmentStatus.PENDING
            checksumBytes = -1L
            cachedChecksum = null
        }
    }

    internal fun setRestoredHasher(restored: SegmentHasher) {
        synchronized(digestLock) {
            val previous = hasher
            hasher = restored
            if (previous != null && previous !== restored) previous.close()
            checksumBytes = -1L
            cachedChecksum = null
        }
    }

    internal fun setRestoredDigest(restored: java.security.MessageDigest) {
        setRestoredHasher(Sha256SegmentHasher(restored))
    }

    internal fun hasActiveHasher(): Boolean = synchronized(digestLock) { hasher != null }

    internal fun snapshotBytesAndChecksum(): Pair<Long, String?> = synchronized(digestLock) {
        effectiveDownloadedBytes to checksumLocked()
    }

    internal fun checksum(): String? = synchronized(digestLock) { checksumLocked() }

    override fun close() {
        synchronized(digestLock) {
            val active = hasher ?: return
            // Preserve the last computed checksum before releasing native resources so
            // post-completion snapshots stay consistent.
            if (checksumBytes != downloadedBytes) {
                cachedChecksum = active.checksum()
                checksumBytes = downloadedBytes
            }
            active.close()
            hasher = null
        }
    }

    private fun checksumLocked(): String? {
        if (checksumBytes == downloadedBytes) return cachedChecksum
        cachedChecksum = hasher?.checksum()
        checksumBytes = downloadedBytes
        return cachedChecksum
    }

    val totalBytes get() = if (endByte == Long.MAX_VALUE) -1 else endByte - startByte + 1
    val currentOffset get() = startByte + downloadedBytes
    val hasRemainingBytes get() = endByte == Long.MAX_VALUE || downloadedBytes < totalBytes
    val remainingBytes get() = if (endByte == Long.MAX_VALUE) Long.MAX_VALUE else (totalBytes - downloadedBytes).coerceAtLeast(0L)
    val effectiveDownloadedBytes get() = if (totalBytes >= 0) minOf(downloadedBytes, totalBytes) else downloadedBytes

    companion object {
        const val MIN_STEAL_DONOR_REMAINING_BYTES = 1024L * 1024L
        const val MAX_STEALS_PER_SEGMENT = 2
        const val STEAL_ALIGNMENT_BYTES = 64L * 1024L
        private const val MIN_RATE_SAMPLE_NANOS = 100_000_000L
        private const val STALLED_DONOR_THRESHOLD_NANOS = 350_000_000L
    }
}

enum class SegmentStatus { PENDING, DOWNLOADING, COMPLETED }
