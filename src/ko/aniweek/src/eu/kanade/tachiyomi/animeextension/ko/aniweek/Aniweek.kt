package eu.kanade.tachiyomi.animeextension.ko.aniweek

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.fireplayerextractor.FireplayerExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

@Source
abstract class Aniweek :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val fireplayerExtractor by lazy { FireplayerExtractor(client, headers) }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = client.get("$baseUrl/").toAnimesPage()

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = client.get(listingUrl("방영중", page)).toAnimesPage()

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = client.get(searchUrl(page, query, filters)).toAnimesPage()

    private fun searchUrl(page: Int, query: String, filters: AnimeFilterList): HttpUrl {
        if (query.isNotBlank()) {
            return baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("bbs")
                .addPathSegment("search.php")
                .addQueryParameter("stx", query)
                .addQueryParameter("page", "$page")
                .build()
        }

        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val weekday = filterList.firstInstanceOrNull<AiringFilter>()?.selected.orEmpty()
        val year = filterList.firstInstanceOrNull<YearFilter>()?.selected.orEmpty()
        val section = filterList.firstInstanceOrNull<SectionFilter>()?.selected.orEmpty()

        return when {
            weekday.isNotBlank() -> listingUrl("방영중", page, weekday = weekday)
            year.isNotBlank() -> listingUrl(if (section == "극장판") "극장판" else "종영", page, year = year)
            section.isNotBlank() -> listingUrl(section, page)
            else -> listingUrl("방영중", page)
        }
    }

    private fun listingUrl(path: String, page: Int = 1, year: String? = null, weekday: String? = null): HttpUrl = baseUrl.toHttpUrl().newBuilder()
        .addPathSegment(path)
        .apply {
            if (page > 1) addQueryParameter("page", "$page")
            year?.takeIf(String::isNotBlank)?.let { addQueryParameter("year", it) }
            weekday?.takeIf(String::isNotBlank)?.let { addQueryParameter("weekday", it) }
        }
        .build()

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("텍스트 검색은 필터를 무시합니다"),
        AiringFilter(),
        YearFilter(),
        SectionFilter(),
    )

    private class AiringFilter :
        UriPartFilter(
            "방영중 요일",
            arrayOf(
                Pair("<선택 안 함>", ""),
                Pair("일요일", "일요일"),
                Pair("월요일", "월요일"),
                Pair("화요일", "화요일"),
                Pair("수요일", "수요일"),
                Pair("목요일", "목요일"),
                Pair("금요일", "금요일"),
                Pair("토요일", "토요일"),
                Pair("기타", "기타"),
            ),
        )

    private class YearFilter :
        UriPartFilter(
            "연도 (종영/극장판)",
            arrayOf(Pair("<선택 안 함>", "")) +
                (Calendar.getInstance().get(Calendar.YEAR) downTo 2010).map { Pair("$it", "$it") }.toTypedArray() +
                arrayOf(
                    Pair("2005-2009", "2005-2009"),
                    Pair("2000-2004", "2000-2004"),
                    Pair("1990-1999", "1990-1999"),
                    Pair("1980-1989", "1980-1989"),
                    Pair("1979 이전", "0-1979"),
                ),
        )

    private class SectionFilter :
        UriPartFilter(
            "목록",
            arrayOf(
                Pair("<선택 안 함>", ""),
                Pair("방영중", "방영중"),
                Pair("종영", "종영"),
                Pair("극장판", "극장판"),
            ),
        )

    private open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        val selected: String get() = vals[state].second
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val page = client.get(baseUrl + anime.url).toPage()

        return SAnimeUpdate(
            anime = if (fetchDetails) page.props.comic?.toSAnime(anime.url) ?: anime else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(anime.url, page.props.episodes) else episodes,
        )
    }

    private suspend fun fetchEpisodes(animeUrl: String, firstPage: PaginatedDto<EpisodeDto>?): List<SEpisode> {
        firstPage ?: return emptyList()
        val data = firstPage.data.toMutableList()
        val baseAnimeUrl = (baseUrl + animeUrl).toHttpUrl()
        for (page in 2..firstPage.lastPage) {
            val nextUrl = baseAnimeUrl.newBuilder().setQueryParameter("page", "$page").build()
            val next = client.get(nextUrl).toPage().props.episodes
                ?: error("Failed to load episode page $page")
            data += next.data
        }
        val total = data.size
        return data.mapIndexed { index, episode -> episode.toSEpisode(index, total) }
    }

    private fun ComicDto.toSAnime(url: String): SAnime = SAnime.create().apply {
        this.url = url
        title = this@toSAnime.title
        thumbnail_url = this@toSAnime.thumbnail?.takeIf(String::isNotBlank)?.let(::storageUrl)
        author = this@toSAnime.author
        artist = director
        description = this@toSAnime.description?.let {
            Jsoup.parseBodyFragment(it.replace(BR_TAG_REGEX, "\n")).wholeText()
                .replace(EXCESS_NEWLINES_REGEX, "\n\n")
                .trim()
        }
        genre = tagsString?.takeIf(String::isNotBlank)
        status = when (category) {
            "방영중" -> SAnime.ONGOING
            "종영", "극장판" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    private fun EpisodeDto.toSEpisode(index: Int, total: Int): SEpisode = SEpisode.create().apply {
        name = title
        url = pathUrl("e", slug)
        date_upload = dateFormat.tryParse(publishedAt?.take(19))
        episode_number = EPISODE_HWA_REGEX.find(title)?.groupValues?.get(1)?.toFloatOrNull()
            ?: title.trim().toFloatOrNull()
            ?: (total - index).toFloat()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val playing = client.get(baseUrl + episode.url).toPage().props.playing ?: return emptyList()
        val videoUrl = playing.body?.url?.takeIf {
            it.startsWith("https://") && FireplayerExtractor.isFireplayerUrl(it)
        } ?: return emptyList()
        return listOf(Hoster(hosterUrl = videoUrl, hosterName = "FirePlayer"))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = fireplayerExtractor.videosFromUrl(hoster.hosterUrl, "$baseUrl/").sortVideos()

    // ============================= Utilities ==============================

    private fun Response.toAnimesPage(): AnimesPage = toPage().toAnimesPage()

    private fun PageDto.toAnimesPage(): AnimesPage {
        props.comics?.let { return AnimesPage(it.data.map { item -> item.toSAnime() }, it.currentPage < it.lastPage) }
        if (props.items.isNotEmpty()) return AnimesPage(props.items.map { it.toSAnime() }, false)
        return AnimesPage(props.sections.flatMap { it.items }.distinctBy { it.slug }.map { it.toSAnime() }, false)
    }

    private fun Response.toPage(): PageDto {
        val data = useAsJsoup().selectFirst("script[data-page=app]")?.data() ?: error("Failed to parse aniweek page")
        return data.parseAs<PageDto>()
    }

    private fun ItemDto.toSAnime(): SAnime = SAnime.create().apply {
        title = this@toSAnime.title
        url = pathUrl("c", slug)
        thumbnail_url = this@toSAnime.thumbnail?.takeIf(String::isNotBlank)?.let(::storageUrl)
        genre = genres.takeIf { it.isNotEmpty() }?.joinToString()
    }

    private fun storageUrl(path: String): String = when {
        path.startsWith("http") -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> "$baseUrl$path"
        else -> "$baseUrl/storage/$path"
    }

    private fun pathUrl(prefix: String, slug: String): String = baseUrl.toHttpUrl().newBuilder()
        .addPathSegment(prefix)
        .apply { slug.trimStart('/').split('/').forEach(::addPathSegment) }
        .build()
        .encodedPath
        .replace("[", "%5B")
        .replace("]", "%5D")

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

        return sortedWith(
            compareBy(
                { it.videoTitle.contains("${quality}p") },
                { it.resolution ?: it.videoTitle.substringBefore("p").toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    // =============================== Models ===============================

    @Serializable
    private class PageDto(
        val props: PropsDto,
    )

    @Serializable
    private class PropsDto(
        val items: List<ItemDto> = emptyList(),
        val comics: PaginatedDto<ItemDto>? = null,
        val sections: List<SectionDto> = emptyList(),
        val comic: ComicDto? = null,
        val episodes: PaginatedDto<EpisodeDto>? = null,
        val playing: PlayingDto? = null,
    )

    @Serializable
    private class PaginatedDto<T>(
        @SerialName("current_page") val currentPage: Int = 1,
        @SerialName("last_page") val lastPage: Int = 1,
        val data: List<T> = emptyList(),
    )

    @Serializable
    private class SectionDto(
        val items: List<ItemDto> = emptyList(),
    )

    @Serializable
    private class ItemDto(
        val slug: String,
        val title: String,
        val thumbnail: String? = null,
        val genres: List<String> = emptyList(),
    )

    @Serializable
    private class ComicDto(
        val title: String,
        val description: String? = null,
        val thumbnail: String? = null,
        val author: String? = null,
        val director: String? = null,
        val category: String? = null,
        @SerialName("tags_string") val tagsString: String? = null,
    )

    @Serializable
    private class EpisodeDto(
        val slug: String,
        val title: String,
        @SerialName("published_at") val publishedAt: String? = null,
    )

    @Serializable
    private class PlayingDto(
        val body: BodyDto? = null,
    )

    @Serializable
    private class BodyDto(
        val url: String? = null,
    )

    companion object {
        private val EPISODE_HWA_REGEX = Regex("""(\d+(?:\.\d+)?)\s*화""")
        private val BR_TAG_REGEX = Regex("""<br\s*/?>\r?\n?""", RegexOption.IGNORE_CASE)
        private val EXCESS_NEWLINES_REGEX = Regex("""\n{3,}""")

        private val dateFormat by lazy {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
        }

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080", "720", "480", "360")
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }
}
