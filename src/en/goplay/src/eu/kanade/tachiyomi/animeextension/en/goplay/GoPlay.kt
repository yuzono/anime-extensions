package eu.kanade.tachiyomi.animeextension.en.goplay

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

@Source
abstract class GoPlay : AniSource() {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 2, period = 1.seconds) {
        it.host == baseUrl.toHttpUrl().host
    }

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = "$baseUrl/browse".toHttpUrl().newBuilder()
            .addQueryParameter("mode", "2")
            .apply { if (page > 1) addQueryParameter("page", page.toString()) }
            .build()
        val doc = fetchDocument(url.toString())
        val (items, hasNext) = GoPlayParser.parseListing(doc)
        return AnimesPage(items, hasNext)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val doc = fetchDocument("$baseUrl/")
        val (items, hasNext) = GoPlayParser.parseListing(doc)
        return AnimesPage(items, hasNext)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotBlank()) {
            baseUrl.toHttpUrl().newBuilder()
                .addQueryParameter("search", query.trim())
                .build()
        } else {
            "$baseUrl/browse".toHttpUrl().newBuilder()
                .apply {
                    GoPlayFilters.applyTo(this, filters)
                    if (page > 1) addQueryParameter("page", page.toString())
                }
                .build()
        }
        val doc = fetchDocument(url.toString())
        val (items, hasNext) = GoPlayParser.parseListing(doc)
        return AnimesPage(items, hasNext)
    }

    override fun getFilterList(): AnimeFilterList = GoPlayFilters.getFilterList()

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val doc = if (fetchDetails || fetchEpisodes) {
            fetchDocument(getAnimeUrl(anime))
        } else {
            null
        }
        val updatedAnime = if (fetchDetails && doc != null) {
            GoPlayParser.parseDetails(doc, anime.url)
        } else {
            anime
        }
        val updatedEpisodes = if (fetchEpisodes && doc != null) {
            GoPlayParser.parseEpisodes(doc, baseUrl)
        } else {
            episodes
        }
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        // GoPlay delivers streams via obfuscated JS-generated DASH/DRM manifests (/stream/stream_dash_v3.mpd?d=...)
        // and encrypted subtitle tokens (/service/subs.vtt?d=...). Native extraction is intentionally omitted;
        // users can watch through the official player by opening the episode in WebView.
        throw IOException(PLAYBACK_WEBVIEW_MESSAGE)
    }

    private suspend fun fetchDocument(url: String): Document {
        val response = client.get(url, headers, ensureSuccess = false)
        val doc = response.use { Jsoup.parse(it.body.string(), it.request.url.toString()) }
        if (GoPlayParser.isTurnstileChallenge(response.code, doc)) {
            throw IOException(VERIFICATION_REQUIRED_MESSAGE)
        }
        if (!response.isSuccessful) {
            throw HttpException(response.code)
        }
        return doc
    }

    companion object {
        private const val VERIFICATION_REQUIRED_MESSAGE =
            "Open GoPlay in WebView to complete verification (session missing or expired)"
        private const val PLAYBACK_WEBVIEW_MESSAGE =
            "Direct playback is unavailable: GoPlay uses obfuscated DASH/DRM streams. Open this episode in WebView to watch with the official player."
    }
}
