package com.elewashy.nexa.feature.update.data

import android.content.Context
import com.elewashy.nexa.BuildConfig
import com.elewashy.nexa.core.common.IoDispatcher
import com.elewashy.nexa.core.network.HttpClientProvider
import com.elewashy.nexa.core.network.awaitResponse
import com.elewashy.nexa.feature.update.data.dto.GitHubReleaseDto
import com.elewashy.nexa.feature.update.domain.model.ReleaseHistoryEntry
import com.elewashy.nexa.feature.update.domain.model.ReleaseInfo
import com.elewashy.nexa.feature.update.domain.model.UpdateInstallationMode
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Thrown when GitHub rate-limits the request: any 429, or a 403 with x-ratelimit-remaining: 0. */
class GitHubRateLimitedException :
    Exception("GitHub rate limit reached, please try again later")

@Singleton
class GitHubUpdateRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val httpClientProvider: HttpClientProvider,
    private val gson: Gson,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : UpdateRepository {

    private val etagCache by lazy { EtagCache(File(context.cacheDir, "github-api-cache")) }

    @Volatile
    private var releasesCache: CachedReleases? = null

    override suspend fun getInstallableReleases(
        includePrereleases: Boolean,
        installationMode: UpdateInstallationMode,
    ): List<ReleaseInfo> = withContext(ioDispatcher) {
        fetchReleasesFromNetwork()
            .also { releasesCache = CachedReleases(it, System.nanoTime()) }
            .filter { !it.draft && (includePrereleases || !it.prerelease) }
            .mapNotNull { it.toReleaseInfo(installationMode) }
    }

    override suspend fun getReleases(includePrereleases: Boolean): List<ReleaseHistoryEntry> =
        withContext(ioDispatcher) {
            val cached = releasesCache?.takeIf { System.nanoTime() - it.fetchedAtNanos < RELEASES_CACHE_TTL_NANOS }
            val releases = cached?.releases ?: fetchReleasesFromNetwork().also {
                releasesCache = CachedReleases(it, System.nanoTime())
            }
            releases
                .filter { !it.draft && (includePrereleases || !it.prerelease) }
                // One malformed release must not fail the whole changelog list.
                .mapNotNull { release ->
                    runCatching { release.toReleaseHistoryEntry() }.getOrNull()
                }
        }

    private suspend fun fetchReleasesFromNetwork(): List<GitHubReleaseDto> {
        val type = object : TypeToken<List<GitHubReleaseDto>>() {}.type
        return buildList {
            var page = 1
            do {
                val body = executeGithubGet("$API_BASE/releases?per_page=$PER_PAGE&page=$page")
                val batch = gson.fromJson<List<GitHubReleaseDto>>(body, type).orEmpty()
                addAll(batch)
                page++
            } while (batch.size == PER_PAGE)
        }
    }

    /**
     * GET with ETag revalidation. Conditional requests returning 304 are free
     * against GitHub's 60 req/h unauthenticated budget, so every endpoint is
     * cached on disk (etag + body) and revalidated instead of refetched.
     */
    private suspend fun executeGithubGet(url: String): String {
        val cached = etagCache.read(url)
        val request = Request.Builder()
            .url(url)
            .githubHeaders()
            .apply { cached?.let { header("If-None-Match", it.etag) } }
            .get()
            .build()

        httpClientProvider.client.newCall(request).awaitResponse().use { response ->
            when {
                response.code == 304 -> {
                    return cached?.body ?: throw Exception("ETag cache lost for $url")
                }
                // 429 is always rate limiting. A 403 only is when GitHub marks
                // the rate budget exhausted (x-ratelimit-remaining: 0); other
                // 403s (abuse detection, IP blocks, SSO) are generic failures.
                response.code == 429 ||
                    (response.code == 403 && response.header("x-ratelimit-remaining") == "0") -> {
                    throw GitHubRateLimitedException()
                }
                !response.isSuccessful -> throw Exception("HTTP ${response.code}")
            }
            val body = response.body.string()
            response.header("ETag")?.let { etag -> etagCache.write(url, etag, body) }
            return body
        }
    }

    private fun GitHubReleaseDto.toReleaseHistoryEntry(): ReleaseHistoryEntry =
        ReleaseHistoryEntry(
            version = tagName.removePrefix("v"),
            description = body.orEmpty(),
            createdAt = releaseDate()
        )

    private fun Request.Builder.githubHeaders(): Request.Builder =
        header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "Nexa/${BuildConfig.VERSION_NAME}")

    private class CachedReleases(
        val releases: List<GitHubReleaseDto>,
        val fetchedAtNanos: Long,
    )

    /** Atomic per-endpoint ETag + body cache, keyed by a hash of the URL. */
    private class EtagCache(private val dir: File) {

        private val lock = Any()

        class Entry(val etag: String, val body: String)

        fun read(url: String): Entry? = synchronized(lock) {
            val file = File(dir, "${key(url)}.cache")
            val text = runCatching { file.readText() }.getOrNull() ?: return null
            val newline = text.indexOf('\n')
            if (newline <= 0) return null
            val etag = text.substring(0, newline).trim()
            if (etag.isEmpty()) return null
            Entry(etag, text.substring(newline + 1))
        }

        fun write(url: String, etag: String, body: String) = synchronized(lock) {
            try {
                dir.mkdirs()
                val key = key(url)
                val target = File(dir, "$key.cache")
                val tmp = File.createTempFile("$key-", ".tmp", dir)
                try {
                    tmp.writeText("$etag\n$body")
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                } catch (e: Exception) {
                    tmp.delete()
                    throw e
                }
            } catch (_: Exception) {
                // Best-effort cache write; failures must not break update checks.
            }
        }

        private fun key(url: String): String =
            MessageDigest.getInstance("SHA-1")
                .digest(url.toByteArray())
                .joinToString(separator = "") { "%02x".format(it) }
    }

    private companion object {
        const val API_BASE = "https://api.github.com/repos/elewashy/Nexa"
        const val PER_PAGE = 30
        const val RELEASES_CACHE_TTL_NANOS = 5L * 60 * 1_000_000_000L
    }
}
