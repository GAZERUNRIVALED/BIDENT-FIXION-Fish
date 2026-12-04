package eu.kanade.tachiyomi.animeextension.id.anichin

import android.util.Log
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.playlistutils.PlaylistUtils
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.vidguardextractor.VidGuardExtractor
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import keiyoushi.annotation.Source
import keiyoushi.lib.autoUnpacker
import keiyoushi.utils.bodyString
import keiyoushi.utils.get
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import org.jsoup.nodes.Element
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Anichin (WordPress / AnimeStream theme).
 * Catalog, search, details and the episode list come from [AnimeStream];
 * this class maps each mirror (embed URL) to an extractor.
 */
@Source
abstract class Anichin : AnimeStream() {

    // ============================== Cover =================================

    /**
     * The original Lua plugin reads `src` first and then `data-src`, and that works on this site.
     * The theme default prefers `data-src`/`srcset` and returns an empty string when they are blank,
     * so pick the first attribute that holds a real (non-placeholder) http(s) URL instead.
     */
    override fun Element.getImageUrl(): String? {
        val direct = IMG_ATTRS.firstNotNullOfOrNull { cleanImageUrl(attr(it)) }
        if (direct != null) return direct.substringBefore("?resize")

        val fromSrcset = SRCSET_ATTRS.firstNotNullOfOrNull { name ->
            cleanImageUrl(attr(name).substringBefore(",").trim().substringBefore(" "))
        }
        return fromSrcset?.substringBefore("?resize")
    }

    private fun cleanImageUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.startsWith("data:")) return null
        val url = when {
            value.startsWith("http") -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") -> baseUrl.trimEnd('/') + value
            else -> return null
        }
        return url.takeUnless { PLACEHOLDER_REGEX.containsMatchIn(it) }
    }

    // ============================ Video Links =============================

    // Do not require `data-index`: only skip the empty "choose a server" option.
    override fun videoListSelector() = "select.mirror option[value]:not([value=\"\"]), ul.mirror a[data-em]"

    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val streamWishExtractor by lazy {
        StreamWishExtractor(client, headers.newBuilder().set("Referer", "$baseUrl/").build())
    }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }

    override fun videoListParse(response: Response): List<Video> {
        val doc = response.useAsJsoup()
        val errors = ConcurrentLinkedQueue<String>()

        val mirrors = doc.select(videoListSelector())
        val fromMirrors = mirrors.parallelCatchingFlatMapBlocking { element ->
            val name = element.text().trim().ifBlank { "Server" }
            val hosterUrl = try {
                getHosterUrl(element)
            } catch (e: Exception) {
                errors += "$name: ${e.brief()}"
                return@parallelCatchingFlatMapBlocking emptyList<Video>()
            }
            fetchVideos(hosterUrl, name, errors)
        }
        if (fromMirrors.isNotEmpty()) return fromMirrors

        // Fallback: no usable mirror list, try the iframe(s) embedded directly in the page.
        val iframes = doc.select(PLAYER_IFRAME_SELECTOR)
            .map { it.attr("abs:src") }
            .filter { it.startsWith("http") }
            .distinct()
        val fromIframes = iframes.parallelCatchingFlatMapBlocking { url -> fetchVideos(url, "Server", errors) }
        if (fromIframes.isNotEmpty()) return fromIframes

        // Nothing worked: surface why instead of a bare "no videos found".
        val summary = "Anichin: mirror=${mirrors.size}, select.mirror=${doc.select("select.mirror").size}, " +
            "iframe=${iframes.size}. " + errors.take(4).joinToString("; ")
        Log.e("Anichin", summary)
        throw Exception(summary.take(400))
    }

    private suspend fun fetchVideos(url: String, name: String, errors: MutableCollection<String>): List<Video> {
        val host = url.toHttpUrlOrNull()?.host ?: "?"
        return try {
            getVideoList(url, name).also {
                if (it.isEmpty()) errors += "$name ($host): kosong"
            }
        } catch (e: Exception) {
            errors += "$name ($host): ${e.brief()}"
            emptyList()
        }
    }

    private fun Throwable.brief() = "${javaClass.simpleName} ${message.orEmpty().take(80)}".trim()

    override suspend fun getVideoList(url: String, name: String): List<Video> {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return emptyList()
        if (SKIP_HOSTS.any { host == it || host.endsWith(".$it") }) return emptyList()

        val prefix = "$name - "
        return when {
            host == "ok.ru" || host.endsWith(".ok.ru") ->
                okruExtractor.videosFromUrl(url, prefix = prefix)

            "dailymotion.com" in host || host == "player.nunadrama.sbs" ->
                dailymotionExtractor.videosFromUrl(normalizeDailymotion(url), prefix = prefix)

            "dood" in host || "playmogo" in host || "dsvplay" in host ->
                doodExtractor.videosFromUrl(url, quality = prefix)

            "strwish" in host || "wish" in host ->
                streamWishExtractor.videosFromUrl(url, prefix)

            "listeamed" in host || "vidguard" in host ->
                vidGuardExtractor.videosFromUrl(url, prefix)

            else -> genericVideos(url, prefix)
        }
    }

    /** Dailymotion embeds come as `...?video=<id>` or `/video/<id>`; rebuild a canonical embed URL. */
    private fun normalizeDailymotion(url: String): String {
        val id = url.toHttpUrlOrNull()?.queryParameter("video")
            ?: DM_PATH_REGEX.find(url)?.groupValues?.get(1)
            ?: return url
        return "https://www.dailymotion.com/embed/video/$id"
    }

    /** Fallback for unknown hosts: scan the embed page (and any packed JS) for .m3u8 / .mp4 links. */
    private suspend fun genericVideos(url: String, prefix: String): List<Video> {
        val origin = url.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}/" } ?: return emptyList()
        val pageHeaders = headers.newBuilder().set("Referer", origin).build()

        val body = client.get(url, pageHeaders).bodyString()
            .replace("\\/", "/")
            .replace("\\u002F", "/")
        val unpacked = autoUnpacker(body)?.replace("\\/", "/")?.replace("\\u002F", "/")
        val text = if (unpacked != null) "$body\n$unpacked" else body

        val hls = M3U8_REGEX.findAll(text).map { it.value }.distinct().toList()
        val mp4 = MP4_REGEX.findAll(text).map { it.value }.distinct().toList()

        val hlsVideos = hls.flatMap { playlist ->
            runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = playlist,
                    referer = url,
                    videoNameGen = { "$prefix$it" },
                )
            }.getOrDefault(emptyList())
        }
        val mp4Videos = mp4.map {
            Video(videoUrl = it, videoTitle = "${prefix}MP4", headers = pageHeaders)
        }
        return hlsVideos + mp4Videos
    }

    companion object {
        private val IMG_ATTRS = listOf("src", "data-src", "data-lazy-src", "data-original")
        private val SRCSET_ATTRS = listOf("srcset", "data-srcset", "data-lazy-srcset")
        private val PLACEHOLDER_REGEX = Regex(
            """(placeholder|loading|blank|spacer|transparent)[^/]*\.(gif|png|svg|jpe?g|webp)""",
            RegexOption.IGNORE_CASE,
        )

        private const val PLAYER_IFRAME_SELECTOR =
            "#pembed iframe, .player-embed iframe, .video-content iframe, #embed_holder iframe, .megavid iframe"

        // Hosts the original Lua plugin found dead or undecodable.
        private val SKIP_HOSTS = setOf(
            "rubyvidhub.com",
            "streamruby.com",
            "rubystm.com",
            "turbovidhls.com",
            "mega.nz",
            "anichin.rpmvid.com",
            "abyssplayer.com",
            "short.icu",
            "short.ink",
            "odysee.com",
            "racaty.my.id",
            "play.d.tube",
        )

        private val DM_PATH_REGEX = Regex("""/video/([\w-]+)""")
        private val M3U8_REGEX = Regex("""https?://[^"'\s?<>\\]+\.m3u8[^"'\s<>\\]*""")
        private val MP4_REGEX = Regex("""https?://[^"'\s?<>\\]+\.mp4[^"'\s<>\\]*""")
    }
}
