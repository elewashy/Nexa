package com.elewashy.nexa.feature.downloads.data.engine

import com.elewashy.nexa.nativebridge.NexaNative
import java.io.Closeable
import java.lang.ref.PhantomReference
import java.lang.ref.ReferenceQueue
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Incremental segment integrity hasher.
 *
 * Uses native SIMD BLAKE3 (`b3:<64-hex>`) when `libnexa_native` is available and falls back
 * transparently to JVM/Conscrypt SHA-256 (`<64-hex>`) otherwise. Both formats coexist in
 * persisted Room checkpoints without requiring a database schema migration.
 */
internal interface SegmentHasher : Closeable {
    /** Consumes all remaining bytes in [buffer], advancing its position to its limit. */
    fun update(buffer: ByteBuffer)

    /** Returns the formatted checkpoint checksum without mutating the running hasher state. */
    fun checksum(): String?

    override fun close() = Unit

    companion object {
        const val BLAKE3_PREFIX = "b3:"

        fun isBlake3Checksum(checksum: String): Boolean = checksum.startsWith(BLAKE3_PREFIX)

        fun stripBlake3Prefix(checksum: String): String = checksum.removePrefix(BLAKE3_PREFIX)

        fun createDefault(): SegmentHasher =
            if (NexaNative.isAvailable) {
                NativeBlake3SegmentHasher.createOrNull() ?: Sha256SegmentHasher()
            } else {
                Sha256SegmentHasher()
            }
    }
}

internal class Sha256SegmentHasher(
    private val digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
) : SegmentHasher {
    override fun update(buffer: ByteBuffer) {
        digest.update(buffer)
    }

    override fun checksum(): String? = runCatching {
        formatHex((digest.clone() as MessageDigest).digest())
    }.getOrNull()

    companion object {
        private const val HEX_DIGITS = "0123456789abcdef"

        fun formatHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            bytes.forEach { byte ->
                val value = byte.toInt() and 255
                append(HEX_DIGITS[value ushr 4])
                append(HEX_DIGITS[value and 15])
            }
        }
    }
}

/**
 * Zero-copy native BLAKE3 hasher backed by `libnexa_native`.
 *
 * Explicit [close] releases the native handle immediately; a [PhantomReference] queue acts as
 * a safety net if a paused [DownloadSegment] is garbage-collected without explicit cleanup.
 */
internal class NativeBlake3SegmentHasher private constructor(
    initialHandle: Long,
) : SegmentHasher {
    private val handle = AtomicLong(initialHandle)
    private val ref = HandleRef(this, handle, queue)

    init {
        liveRefs.add(ref)
        drainReaperQueue()
    }

    override fun update(buffer: ByteBuffer) {
        val remaining = buffer.remaining()
        if (remaining <= 0) return
        val h = handle.get()
        if (h <= 0L) return
        if (buffer.isDirect) {
            val pos = buffer.position()
            check(NexaNative.blake3UpdateDirect(h, buffer, pos, remaining)) {
                "Native BLAKE3 direct update failed"
            }
            buffer.position(pos + remaining)
        } else {
            val scratch = ByteBuffer.allocateDirect(remaining)
            scratch.put(buffer)
            scratch.flip()
            check(NexaNative.blake3UpdateDirect(h, scratch, 0, remaining)) {
                "Native BLAKE3 scratch update failed"
            }
        }
    }

    override fun checksum(): String? {
        val h = handle.get()
        if (h <= 0L) return null
        val hex = NexaNative.blake3DigestHex(h) ?: return null
        return SegmentHasher.BLAKE3_PREFIX + hex
    }

    override fun close() {
        val h = handle.getAndSet(0L)
        if (h > 0L) {
            NexaNative.blake3Release(h)
        }
        liveRefs.remove(ref)
        ref.clear()
    }

    private class HandleRef(
        referent: NativeBlake3SegmentHasher,
        val handle: AtomicLong,
        q: ReferenceQueue<NativeBlake3SegmentHasher>,
    ) : PhantomReference<NativeBlake3SegmentHasher>(referent, q)

    companion object {
        private val queue = ReferenceQueue<NativeBlake3SegmentHasher>()
        private val liveRefs = ConcurrentHashMap.newKeySet<HandleRef>()

        fun createOrNull(): NativeBlake3SegmentHasher? {
            val h = NexaNative.blake3Create()
            return if (h > 0L) NativeBlake3SegmentHasher(h) else null
        }

        fun fromHandle(handle: Long): NativeBlake3SegmentHasher {
            require(handle > 0L) { "Invalid native BLAKE3 handle: $handle" }
            return NativeBlake3SegmentHasher(handle)
        }

        private fun drainReaperQueue() {
            while (true) {
                val polled = queue.poll() as? HandleRef ?: break
                liveRefs.remove(polled)
                val h = polled.handle.getAndSet(0L)
                if (h > 0L && NexaNative.isAvailable) {
                    NexaNative.blake3Release(h)
                }
            }
        }
    }
}
