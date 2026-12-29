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

    internal fun updateDigestAndAdvance(buffer: java.nio.ByteBuffer, count: Int) {
        synchronized(digestLock) {
            val active = hasher ?: SegmentHasher.createDefault().also { hasher = it }
            active.update(buffer)
            downloadedBytes += count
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
    val remainingBytes get() = if (endByte == Long.MAX_VALUE) Long.MAX_VALUE else totalBytes - downloadedBytes
    val effectiveDownloadedBytes get() = if (totalBytes >= 0) minOf(downloadedBytes, totalBytes) else downloadedBytes
}

enum class SegmentStatus { PENDING, DOWNLOADING, COMPLETED }
