package com.elewashy.nexa.feature.update.data

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import com.elewashy.nexa.R
import com.elewashy.nexa.core.network.HttpClientProvider
import com.elewashy.nexa.core.network.awaitResponse
import com.elewashy.nexa.feature.update.domain.model.ReleaseInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Properties
import javax.inject.Inject

/** Thrown when a downloaded update fails integrity verification. */
class UpdateVerificationException(message: String) : Exception(message)

/** Thrown when the metadata receipt for a downloaded update cannot be written. */
class UpdateMetadataException(cause: Throwable) : Exception(cause)

/**
 * Handles downloading, resuming, verifying, and storing self-update APK artifacts under
 * `filesDir/update`.
 */
class UpdateApkDownloader @Inject constructor(
    @param:ApplicationContext private val appContext: Context,
    private val httpClientProvider: HttpClientProvider,
) {
    private val updateDir: File by lazy { File(appContext.filesDir, "update") }

    @Volatile
    private var activeCall: Call? = null

    fun apkFile(release: ReleaseInfo): File = File(updateDir, release.assetName)

    fun partialApkFile(release: ReleaseInfo): File = File(updateDir, "${release.assetName}.part")

    fun metadataFile(release: ReleaseInfo): File = File(updateDir, "${release.assetName}.meta")

    fun cancelActiveCall() {
        activeCall?.cancel()
    }

    /** Deletes files not belonging to [release] while preserving an in-progress `.part` file. */
    fun cleanOrphanFiles(release: ReleaseInfo) {
        val allowed = setOf(
            apkFile(release).name,
            partialApkFile(release).name,
            metadataFile(release).name,
        )
        updateDir.listFiles()?.forEach { file ->
            if (file.name !in allowed && !file.delete()) {
                Log.w(TAG, "Failed to delete orphan update file: ${file.name}")
            }
        }
    }

    /** Re-verifies a stored APK against its metadata receipt, SHA-256 digest, and signing cert. */
    fun verifyStoredUpdate(release: ReleaseInfo): Boolean {
        val apk = apkFile(release)
        val meta = metadataFile(release)
        if (!apk.exists() || apk.length() == 0L) {
            meta.delete()
            return false
        }

        val metadata = readMetadata(meta)
        val recordedSha = metadata?.getProperty(KEY_SHA256)
        val valid = metadata != null &&
            metadata.getProperty(KEY_VERSION) == release.version &&
            !recordedSha.isNullOrBlank() &&
            recordedSha.equals(UpdateArtifactVerifier.sha256Hex(apk), ignoreCase = true) &&
            matchesRelease(apk, release)

        if (!valid) {
            apk.delete()
            meta.delete()
        }
        return valid
    }

    /**
     * Downloads, verifies (checksum + signing certificate), records metadata, and atomically
     * finalizes the APK for [release].
     */
    suspend fun downloadAndVerify(
        release: ReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ) {
        val apk = apkFile(release)
        val partial = partialApkFile(release)
        val meta = metadataFile(release)
        apk.parentFile?.mkdirs()
        apk.delete()
        meta.delete()

        val inlineSha256 = downloadWithResume(release.downloadUrl, release.fileSize, partial, onProgress)
        currentCoroutineContext().ensureActive()

        val actualSha256 = inlineSha256 ?: UpdateArtifactVerifier.sha256Hex(partial)
        val verifiedByChecksum = verifyChecksum(release, apk.name, actualSha256)

        if (!matchesRelease(partial, release)) {
            throw UpdateVerificationException(
                appContext.getString(R.string.update_verification_failed_signature),
            )
        }

        // Write metadata before rename so a failed receipt write leaves the verified .part intact.
        try {
            writeMetadata(meta, release.version, actualSha256, verifiedByChecksum)
        } catch (e: Exception) {
            meta.delete()
            throw UpdateMetadataException(e)
        }

        currentCoroutineContext().ensureActive()

        if (!partial.renameTo(apk)) {
            meta.delete()
            throw Exception("Failed to finalize update APK")
        }
    }

    fun deleteFinalizedFiles(release: ReleaseInfo) {
        apkFile(release).delete()
        metadataFile(release).delete()
    }

    fun deleteAllFiles(release: ReleaseInfo) {
        apkFile(release).delete()
        partialApkFile(release).delete()
        metadataFile(release).delete()
    }

    /** Downloads into [partialFile] and returns the SHA-256 hex digest when hashed inline from byte 0. */
    private suspend fun downloadWithResume(
        url: String,
        expectedReleaseSize: Long,
        partialFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): String? {
        var retriedAfterInvalidRange = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val existingBytes = if (partialFile.exists()) partialFile.length() else 0L
            if (expectedReleaseSize > 0L && existingBytes == expectedReleaseSize) {
                onProgress(existingBytes, expectedReleaseSize)
                return null
            }
            if (expectedReleaseSize > 0L && existingBytes > expectedReleaseSize) {
                partialFile.delete()
            }
            val resumeOffset = if (partialFile.exists()) partialFile.length() else 0L
            val request = Request.Builder()
                .url(url)
                .get()
                .apply { if (resumeOffset > 0L) header("Range", "bytes=$resumeOffset-") }
                .build()

            var restartFromScratch = false
            val call = httpClientProvider.client.newCall(request)
            activeCall = call
            try {
                call.awaitResponse().use { response ->
                    when {
                        response.code == HTTP_RANGE_NOT_SATISFIABLE && resumeOffset > 0L -> {
                            partialFile.delete()
                            restartFromScratch = !retriedAfterInvalidRange
                            retriedAfterInvalidRange = true
                        }
                        !response.isSuccessful -> throw Exception("HTTP ${response.code}")
                        else -> {
                            val body = response.body
                            val rangeHeader = response.header("Content-Range")
                            val validPartial = response.code == HTTP_PARTIAL_CONTENT &&
                                resumeOffset > 0L &&
                                contentRangeStart(rangeHeader) == resumeOffset
                            if (response.code == HTTP_PARTIAL_CONTENT && !validPartial) {
                                partialFile.delete()
                                restartFromScratch = !retriedAfterInvalidRange
                                retriedAfterInvalidRange = true
                                return@use
                            }
                            val bodyLen = body.contentLength()
                            val expectedTotal = if (validPartial) {
                                contentRangeTotal(rangeHeader)
                                    ?: if (bodyLen > 0L) resumeOffset + bodyLen else -1L
                            } else {
                                bodyLen
                            }
                            val reportedTotal = expectedTotal.coerceAtLeast(0L)
                            var totalRead = if (validPartial) resumeOffset else 0L
                            var lastReportedNanos = System.nanoTime()
                            onProgress(totalRead, reportedTotal)

                            val inlineDigest = if (!validPartial) java.security.MessageDigest.getInstance("SHA-256") else null
                            FileOutputStream(partialFile, validPartial).use { output ->
                                val input = body.byteStream()
                                val buffer = ByteArray(IO_BUFFER_SIZE)
                                var bytesRead: Int
                                while (input.read(buffer).also { bytesRead = it } != -1) {
                                    currentCoroutineContext().ensureActive()
                                    output.write(buffer, 0, bytesRead)
                                    inlineDigest?.update(buffer, 0, bytesRead)
                                    totalRead += bytesRead
                                    val now = System.nanoTime()
                                    if (now - lastReportedNanos >= PROGRESS_THROTTLE_NANOS) {
                                        lastReportedNanos = now
                                        onProgress(totalRead, reportedTotal)
                                    }
                                }
                                output.flush()
                            }
                            onProgress(totalRead, reportedTotal)

                            if (expectedTotal > 0L && partialFile.length() != expectedTotal) {
                                throw Exception("Downloaded size does not match content length")
                            }
                            return inlineDigest?.digest()?.joinToString(separator = "") { "%02x".format(it) }
                        }
                    }
                }
            } finally {
                activeCall = null
            }
            if (!restartFromScratch) {
                throw Exception("HTTP $HTTP_RANGE_NOT_SATISFIABLE while resuming update download")
            }
        }
    }

    /** Fail-closed when a release publishes a checksum asset; logs a warning only when absent. */
    private suspend fun verifyChecksum(release: ReleaseInfo, apkName: String, actualSha256: String): Boolean {
        val checksumUrl = release.checksumUrl ?: run {
            Log.w(TAG, "Release ${release.version} has no checksum asset; verifying by signing cert only")
            return false
        }

        val request = Request.Builder().url(checksumUrl).get().build()
        val call = httpClientProvider.client.newCall(request)
        activeCall = call
        val content = try {
            call.awaitResponse().use { response ->
                if (!response.isSuccessful) {
                    throw Exception("HTTP ${response.code} while fetching checksum asset")
                }
                response.body.string()
            }
        } finally {
            activeCall = null
        }

        val expectedSha256 = UpdateArtifactVerifier.parseExpectedSha256(content, apkName) ?: run {
            Log.e(TAG, "Checksum asset has no parseable entry for $apkName")
            throw UpdateVerificationException(
                appContext.getString(R.string.update_verification_failed_unparseable_checksum),
            )
        }
        if (!expectedSha256.equals(actualSha256, ignoreCase = true)) {
            throw UpdateVerificationException(
                appContext.getString(R.string.update_verification_failed_checksum),
            )
        }
        return true
    }

    @Suppress("DEPRECATION")
    private fun matchesRelease(file: File, release: ReleaseInfo): Boolean {
        val pm = appContext.packageManager
        val archive = pm.getPackageArchiveInfo(file.absolutePath, 0) ?: return false
        if (archive.packageName != release.targetPackage || archive.versionName != release.version) return false
        val installed = try {
            pm.getPackageInfo(release.targetPackage, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        val newerVersionCode = installed == null ||
            PackageInfoCompat.getLongVersionCode(archive) > PackageInfoCompat.getLongVersionCode(installed)
        return newerVersionCode && UpdateArtifactVerifier.isSignedByInstalledAppSigner(appContext, file)
    }

    private fun readMetadata(file: File): Properties? =
        if (!file.exists()) null
        else runCatching {
            file.inputStream().use { input -> Properties().apply { load(input) } }
        }.getOrNull()

    private fun writeMetadata(file: File, version: String, sha256: String, verifiedByChecksum: Boolean) {
        val properties = Properties().apply {
            setProperty(KEY_VERSION, version)
            setProperty(KEY_SHA256, sha256)
            setProperty(KEY_VERIFIED_BY_CHECKSUM, verifiedByChecksum.toString())
        }
        file.outputStream().use { output -> properties.store(output, null) }
    }

    private fun contentRangeStart(header: String?): Long? {
        val range = header?.trim() ?: return null
        if (!range.startsWith("bytes ", ignoreCase = true)) return null
        return range.substring(6).substringBefore('-', "").trim().toLongOrNull()
    }

    private fun contentRangeTotal(header: String?): Long? {
        val total = header?.substringAfterLast('/', "")?.trim()
        return total?.takeIf { it.isNotEmpty() && it != "*" }?.toLongOrNull()
    }

    private companion object {
        const val TAG = "UpdateApkDownloader"
        const val IO_BUFFER_SIZE = 64 * 1024
        const val PROGRESS_THROTTLE_NANOS = 100_000_000L
        const val HTTP_PARTIAL_CONTENT = 206
        const val HTTP_RANGE_NOT_SATISFIABLE = 416
        const val KEY_VERSION = "version"
        const val KEY_SHA256 = "sha256"
        const val KEY_VERIFIED_BY_CHECKSUM = "verifiedByChecksum"
    }
}
