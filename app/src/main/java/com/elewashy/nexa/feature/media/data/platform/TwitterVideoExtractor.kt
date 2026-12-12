package com.elewashy.nexa.feature.media.data.platform

import android.util.Log
import com.elewashy.nexa.feature.media.data.ExtractionException
import com.elewashy.nexa.feature.media.domain.MediaPageClassifier
import com.elewashy.nexa.feature.media.domain.model.MediaPlatform
import com.elewashy.nexa.feature.media.domain.model.ExtractionError
import com.elewashy.nexa.feature.media.domain.model.ExtractionResult
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import javax.inject.Inject

/**
 * X / Twitter posts.
 *
 * X's syndication endpoint (see [TwitterSyndication]) returns a tweet's
 * photos and progressive MP4 renditions directly from X's CDN in one small
 * JSON request, and is usually already cached from the browser's
 * download-button check. twitsave.com is only a fallback, for tweets the
 * endpoint does not serve or videos it lists without MP4 renditions.
 */
internal class TwitterVideoExtractor @Inject constructor(
    private val support: MediaExtractionSupport,
    private val tweets: TwitterSyndicationDataSource,
) : PlatformVideoExtractor {

    override val platform = MediaPlatform.TWITTER

    override suspend fun extract(url: String): ExtractionResult {
        val tweetId = MediaPageClassifier.classify(url)?.takeIf { it.platform == MediaPlatform.TWITTER }?.contentId
            ?: throw ExtractionException("Not a tweet URL", ExtractionError.UNSUPPORTED)

        val tweet = try {
            tweets.tweet(tweetId)
        } catch (e: IOException) {
            Log.w(TAG, "Syndication lookup failed, falling back: ${e.message}")
            null
        }

        if (tweet != null) {
            if (!tweet.hasMedia) throw ExtractionException("The post has no media")
            // Complete unless X reported a video without listing its MP4 renditions.
            if (!tweet.hasVideo || tweet.videos.isNotEmpty()) {
                return ExtractionResult.success(PLATFORM_NAME, videoOptions(tweet.videos), tweet.photos)
            }
        }

        return ExtractionResult.success(PLATFORM_NAME, fetchTwitsaveVideos(url), tweet?.photos.orEmpty())
    }

    private suspend fun fetchTwitsaveVideos(url: String): Map<String, String> {
        val request = Request.Builder()
            .url("$TWITSAVE_INFO_URL${URLEncoder.encode(url, "UTF-8")}")
            .header("User-Agent", MediaExtractionSupport.USER_AGENT_DESKTOP)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()

        val html = support.executeOrThrow(request).use { MediaExtractionSupport.readUtf8Bounded(it.body.source()) }
        val videos = linkedMapOf<String, String>()

        // Preferred: resolution-labelled download links inside individual <li> blocks (linear scan).
        var searchFrom = 0
        while (searchFrom < html.length) {
            val liStart = html.indexOf("<li", searchFrom, ignoreCase = true)
            if (liStart < 0) break
            val liEnd = html.indexOf("</li>", liStart, ignoreCase = true)
            if (liEnd < 0) break
            val block = html.substring(liStart, liEnd)
            val linkMatch = DOWNLOAD_RE.find(block)
            val resMatch = RESOLUTION_RE.find(block)
            if (linkMatch != null && resMatch != null) {
                videos[resMatch.groupValues[1]] =
                    MediaExtractionSupport.decodeBase64Url(linkMatch.groupValues[1], FILE_RE, TAG)
            }
            searchFrom = liEnd + 5
        }

        // Fallback: unlabelled download links.
        if (videos.isEmpty()) {
            DOWNLOAD_RE.findAll(html).forEachIndexed { index, match ->
                videos["Quality_${index + 1}"] = MediaExtractionSupport.decodeBase64Url(match.groupValues[1], FILE_RE, TAG)
            }
        }

        if (videos.isEmpty()) throw ExtractionException("No video found in this tweet")
        return videos
    }

    internal companion object {
        private const val TAG = "TwitterVideoExtractor"
        private const val PLATFORM_NAME = "Twitter/X"
        private const val TWITSAVE_INFO_URL = "https://twitsave.com/info?url="
        private val RESOLUTION_RE = Regex("""Video\s+Resolution:\s*(\d+x\d+)""", RegexOption.IGNORE_CASE)
        private val DOWNLOAD_RE = Regex("""href="(https://twitsave\.com/download\?file=[^"]+)"""")
        private val FILE_RE = Regex("""file=([^&]+)""")

        /**
         * Quality options for the tweet's videos (see
         * [MediaExtractionSupport.multiVideoOptions]). Renditions are labelled
         * by resolution (`1280x720`, shown as 720p), or by their rank when X
         * reports no size.
         */
        fun videoOptions(videos: List<TweetVideo>): Map<String, String> {
            val labels = HashMap<String, String>()
            val versions = videos.map { video ->
                video.variants.mapIndexed { index, variant ->
                    val sized = variant.width > 0 && variant.height > 0
                    labels.putIfAbsent(variant.url, if (sized) "${variant.width}x${variant.height}" else "Quality_${index + 1}")
                    VideoVersion(variant.url, variant.width, variant.height)
                }
            }
            return MediaExtractionSupport.multiVideoOptions(versions) { labels.getValue(it.url) }
        }
    }
}
