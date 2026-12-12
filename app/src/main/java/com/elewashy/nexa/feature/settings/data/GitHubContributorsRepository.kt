package com.elewashy.nexa.feature.settings.data

import com.elewashy.nexa.core.common.IoDispatcher
import com.elewashy.nexa.core.network.HttpClientProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import javax.inject.Inject
import javax.inject.Singleton

/** Fetches GitHub repository contributors and caches them for the process lifetime. */
@Singleton
class GitHubContributorsRepository @Inject constructor(
    private val httpClientProvider: HttpClientProvider,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    data class Contributor(
        val username: String,
        val avatarUrl: String,
        val profileUrl: String,
    )

    @Volatile
    private var cache: List<Contributor>? = null

    suspend fun getContributors(refresh: Boolean = false): List<Contributor> {
        if (!refresh) cache?.let { return it }
        return withContext(ioDispatcher) {
            if (!refresh) cache?.let { return@withContext it }

            val request = Request.Builder()
                .url(CONTRIBUTORS_API_URL)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/vnd.github+json")
                .build()

            val contributors = httpClientProvider.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("GitHub request failed: ${response.code}")
                }
                parseContributors(response.body.string())
            }

            contributors.also { cache = it }
        }
    }

    private fun parseContributors(json: String): List<Contributor> {
        val array = JSONArray(json)
        return buildList(array.length()) {
            for (i in 0 until array.length()) {
                val entry = array.getJSONObject(i)
                val username = entry.optString("login")
                if (username.isBlank()) continue
                add(
                    Contributor(
                        username = username,
                        avatarUrl = entry.optString("avatar_url"),
                        profileUrl = entry.optString("html_url").ifBlank { "https://github.com/$username" },
                    ),
                )
            }
        }
    }

    private companion object {
        const val USER_AGENT = "Nexa"
        const val CONTRIBUTORS_API_URL = "https://api.github.com/repos/elewashy/Nexa/contributors?per_page=30"
    }
}
