package eu.kanade.tachiyomi.animeextension.id.anichin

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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Anichin (WordPress / AnimeStream theme).
 * Catalog, search, details and the episode list come from [AnimeStream];
 * this class only maps each mirror (embed URL) to an extractor.
 */
@Source
abstract class Anichin : AnimeStream() {

    // ============================ Video Links =============================

    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val streamWishExtractor by lazy {
        StreamWishExtractor(client, headers.newBuilder().set("Referer", "$baseUrl/").build())
    }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }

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
