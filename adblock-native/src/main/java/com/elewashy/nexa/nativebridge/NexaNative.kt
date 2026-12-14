package com.elewashy.nexa.nativebridge

import java.io.File

/**
 * Loads `libnexa_native` once per process and exposes low-level JNI entry points.
 *
 * On Android, `System.loadLibrary("nexa_native")` loads the ABI-matched `.so` from `jniLibs`.
 * On JVM unit tests, the host-compiled library is loaded from `-Dnexa.native.lib.dir` when present.
 * Callers must check [isAvailable] and fall back cleanly to the Kotlin implementation when native
 * loading is unavailable (e.g., `-PdisableNativeBuild=true`).
 */
object NexaNative {
    const val EXPECTED_ABI_VERSION = 1

    private const val LIB_NAME = "nexa_native"
    private const val HOST_DIR_PROPERTY = "nexa.native.lib.dir"

    @Volatile
    private var loaded: Boolean? = null

    /** True once `libnexa_native` is loaded and reports [EXPECTED_ABI_VERSION]. */
    val isAvailable: Boolean
        get() {
            loaded?.let { return it }
            return synchronized(this) {
                loaded?.let { return it }
                val ok = tryLoad() && runCatching { nativeAbiVersion() == EXPECTED_ABI_VERSION }.getOrDefault(false)
                loaded = ok
                ok
            }
        }

    fun abiVersion(): Int = if (isAvailable) nativeAbiVersion() else -1

    private fun tryLoad(): Boolean {
        val hostDir = System.getProperty(HOST_DIR_PROPERTY)?.takeIf(String::isNotBlank)
        if (hostDir != null) {
            val candidates = listOf("lib$LIB_NAME.so", "lib$LIB_NAME.dylib", "$LIB_NAME.dll")
            for (name in candidates) {
                val file = File(hostDir, name)
                if (file.isFile) {
                    return try {
                        @Suppress("UnsafeDynamicallyLoadedCode")
                        System.load(file.absolutePath)
                        true
                    } catch (_: UnsatisfiedLinkError) {
                        false
                    }
                }
            }
        }
        return try {
            System.loadLibrary(LIB_NAME)
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    @JvmStatic
    private external fun nativeAbiVersion(): Int
}
