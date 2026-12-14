package com.elewashy.nexa

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic loopback HTTP/1.1 Range server shared by on-device download instrumented tests.
 */
internal class LocalRangeServer(
    private val data: ByteArray,
    private val etag: String = "\"etag-v1\"",
    private val throttleChunkDelayMs: Long = 0L,
) : AutoCloseable {
    private val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(true)
    private val pool = Executors.newCachedThreadPool()
    private val requestCount = AtomicInteger(0)

    init {
        pool.submit {
            while (running.get()) {
                val conn = try {
                    socket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    continue
                }
                pool.submit { handle(conn) }
            }
        }
    }

    fun url(path: String): String = "http://127.0.0.1:${socket.localPort}$path"

    private fun handle(conn: Socket) {
        conn.use { s ->
            s.soTimeout = 10_000
            val inp = BufferedInputStream(s.getInputStream())
            val out = BufferedOutputStream(s.getOutputStream())
            val headerBytes = readHeaders(inp) ?: return
            val lines = String(headerBytes, Charsets.ISO_8859_1).split("\r\n")
            val rangeHeader = lines.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()
            requestCount.incrementAndGet()

            var start = 0
            var end = data.size - 1
            var partial = false
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                val spec = rangeHeader.removePrefix("bytes=")
                val parts = spec.split('-')
                start = parts[0].toIntOrNull() ?: 0
                end = parts.getOrNull(1)?.takeIf(String::isNotEmpty)?.toIntOrNull() ?: (data.size - 1)
                end = minOf(end, data.size - 1)
                partial = true
            }
            val length = (end - start + 1).coerceAtLeast(0)
            val status = if (partial) "206 Partial Content" else "200 OK"
            val headers = buildString {
                append("HTTP/1.1 ").append(status).append("\r\n")
                append("Content-Type: application/octet-stream\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("ETag: ").append(etag).append("\r\n")
                append("Content-Length: ").append(length).append("\r\n")
                if (partial) {
                    append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(data.size).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray(Charsets.ISO_8859_1))
            out.flush()
            var pos = start
            val chunkSize = 64 * 1024
            while (pos <= end && running.get()) {
                val n = minOf(chunkSize, end - pos + 1)
                out.write(data, pos, n)
                out.flush()
                pos += n
                if (throttleChunkDelayMs > 0L) {
                    try {
                        Thread.sleep(throttleChunkDelayMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }
    }

    private fun readHeaders(inp: BufferedInputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var state = 0
        while (out.size() < 16_384) {
            val b = inp.read()
            if (b < 0) return null
            out.write(b)
            state = when {
                b == '\r'.code && (state == 0 || state == 2) -> state + 1
                b == '\n'.code && (state == 1 || state == 3) -> state + 1
                else -> 0
            }
            if (state == 4) return out.toByteArray()
        }
        return null
    }

    override fun close() {
        running.set(false)
        try {
            socket.close()
        } catch (_: Exception) {
            // Ignore shutdown errors.
        }
        pool.shutdownNow()
        try {
            pool.awaitTermination(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
