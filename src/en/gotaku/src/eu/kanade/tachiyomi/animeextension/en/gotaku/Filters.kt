package eu.kanade.tachiyomi.animeextension.en.gotaku

import android.util.Log
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.utils.applicationContext
import keiyoushi.utils.parseAs
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import kotlin.time.Duration.Companion.seconds

object Filters {
    private const val GENRE_PARAM = "genre"
    private const val THEME_PARAM = "tag"

    private const val CACHE_SCHEMA = 2

    /** Filters change rarely; a cache older than this refetches (bounded retry). */
    private const val CACHE_TTL_MS = 3 * 24 * 60 * 60 * 1000L

    private const val FETCH_BACKOFF_MS = 60 * 1000L

    private val cacheDir = applicationContext.filesDir
    private val cacheFile = File(cacheDir, "gotaku_filters_v$CACHE_SCHEMA.json")

    /** Deadline for the next fetch attempt after a failure; 0 = no backoff. */
    @Volatile private var retryAfter = 0L

    init {
        // Drop caches written before schema versioning; the next fetch repopulates.
        File(cacheDir, "gotaku_filters.json").delete()
    }

    class FilterData(
        val genres: List<Pair<String, String>>, // label -> numeric id
        val themes: List<Pair<String, String>>,
        val types: List<Pair<String, String>>,
        val statuses: List<Pair<String, String>>,
        val seasons: List<Pair<String, String>>,
        val ratings: List<Pair<String, String>>,
        val years: List<Pair<String, String>>,
        val countries: List<Pair<String, String>>,
    )

    /** True when a cache exists AND is recent enough to trust. */
    fun hasCache(): Boolean = cacheFile.exists() &&
        System.currentTimeMillis() - cacheFile.lastModified() <= CACHE_TTL_MS

    fun shouldFetch(): Boolean = System.currentTimeMillis() >= retryAfter && !hasCache()

    fun getFilterList(): AnimeFilterList {
        val data = loadCachedFilters() ?: return AnimeFilterList(SortFilter(), TrackFilter())
        return buildList(data)
    }

    fun fetchAndCacheFilters(client: OkHttpClient, headers: Headers, apiUrl: String) {
        try {
            val filterClient = client.newBuilder()
                .connectTimeout(3.seconds)
                .readTimeout(5.seconds)
                .build()

            filterClient.newCall(Request.Builder().url("$apiUrl/filters").headers(headers).build()).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w("Gotaku", "Failed to fetch filters: ${response.code}")
                    retryAfter = System.currentTimeMillis() + FETCH_BACKOFF_MS
                    return
                }
                val jsonString = response.body.string()
                val data = runCatching { jsonString.parseAs<FiltersResponseDto>() }
                    .onFailure { Log.w("Gotaku", "Undecodable filter response (${jsonString.length}B)", it) }
                    .getOrNull()?.data
                if (data == null) {
                    retryAfter = System.currentTimeMillis() + FETCH_BACKOFF_MS
                    return
                }
                retryAfter = 0
                val tmp = File.createTempFile("filters", ".tmp", cacheDir)
                try {
                    tmp.writeText(jsonString)
                    if (!tmp.renameTo(cacheFile)) {
                        cacheFile.delete()
                        check(tmp.renameTo(cacheFile)) { "Failed to move filter cache into place" }
                    }
                } finally {
                    tmp.delete()
                }
            }
        } catch (e: Exception) {
            Log.e("Gotaku", "Error fetching filters", e)
            retryAfter = System.currentTimeMillis() + FETCH_BACKOFF_MS
        }
    }

    private fun loadCachedFilters(): FilterData? {
        if (!cacheFile.exists()) return null
        return try {
            val dto = cacheFile.readText().parseAs<FiltersResponseDto>().data
            FilterData(
                genres = dto.genres.map { it.name to it.id.toString() }.distinct(),
                themes = dto.themes.map { it.name to it.id.toString() }.distinct(),
                types = dto.types.map { it.label to it.value }.distinct(),
                statuses = dto.statuses.map { it.label to it.value }.distinct(),
                seasons = dto.seasons.map { it.label to it.value }.distinct(),
                ratings = dto.ratings.map { it.label to it.value }.distinct(),
                years = dto.years.map { it.label to it.value }.distinct(),
                countries = dto.countries.map { it.label to it.value }.distinct(),
            )
        } catch (_: Exception) {
            cacheFile.delete()
            null
        }
    }

    // ============================== Filters ===============================
    class SortFilter : AnimeFilter.Select<String>("Sort By", SORT_ENTRIES, 0) {
        fun getValue() = SORT_VALUES[state]

        companion object {
            private val SORT_ENTRIES = arrayOf(
                "Relevance",
                "Recently updated",
                "Trending",
                "Highest rated",
                "MAL score",
                "Most viewed",
                "Newest",
                "Name A–Z",
            )
            private val SORT_VALUES = arrayOf(
                null,
                "latest",
                "trending_week",
                "score",
                "mal_score",
                "views",
                "new_releases",
                "name",
            )
        }
    }

    class TrackFilter : AnimeFilter.Select<String>("Audio", arrayOf("Any", "Sub", "Dub"), 0) {
        fun getValue(): String? = if (state == 0) null else VALUES[state]

        companion object {
            private val VALUES = arrayOf(null, "sub", "dub")
        }
    }

    class SelectFilter(
        name: String,
        val param: String,
        private val optionValues: List<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(name, arrayOf("Any") + optionValues.map { it.first }) {
        fun getValue(): String? = if (state == 0) null else optionValues[state - 1].second
    }

    class TriStateVal(name: String, val value: String) : AnimeFilter.TriState(name)

    class TriStateGroup(
        name: String,
        val param: String,
        values: List<Pair<String, String>>,
    ) : AnimeFilter.Group<TriStateVal>(name, values.map { TriStateVal(it.first, it.second) })

    class TagModeFilter :
        AnimeFilter.Select<String>(
            "Tag Match Mode",
            arrayOf("Any (OR)", "All (AND)"),
            1,
        ) {
        fun getValue(): String? = when (state) {
            0 -> "any"
            1 -> null
            else -> null
        }
    }

    private fun buildList(d: FilterData) = AnimeFilterList(
        SortFilter(),
        SelectFilter("Format", "type", d.types),
        SelectFilter("Status", "status", d.statuses),
        SelectFilter("Season", "season", d.seasons),
        SelectFilter("Year", "year", d.years),
        SelectFilter("Country", "country", d.countries),
        TrackFilter(),
        SelectFilter("Content Rating", "rating", d.ratings),
        TriStateGroup("Genres", GENRE_PARAM, d.genres),
        TriStateGroup("Themes", THEME_PARAM, d.themes),
        TagModeFilter(),
    )
}
