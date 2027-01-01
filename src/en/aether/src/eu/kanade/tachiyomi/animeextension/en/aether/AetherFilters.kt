package eu.kanade.tachiyomi.animeextension.en.aether

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.utils.firstInstanceOrNull

object AetherFilters {

    open class UriPartFilter(
        displayName: String,
        val vals: Array<Pair<String, String>>,
        default: Int = 0,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray(), default) {
        fun toUriPart(): String = vals[state].second
    }

    class TypeFilter :
        UriPartFilter(
            "Type",
            arrayOf(
                Pair("Movies", "movie"),
                Pair("TV Shows", "tv"),
            ),
        )

    class SortFilter :
        UriPartFilter(
            "Sort by",
            arrayOf(
                Pair("Popularity", "popularity.desc"),
                Pair("Release date", "date_desc"),
                Pair("Rating", "vote_average.desc"),
                Pair("Vote count", "vote_count.desc"),
            ),
        )

    class GenreFilter :
        UriPartFilter(
            "Genre",
            arrayOf(
                Pair("All", ""),
                Pair("Action", "28"),
                Pair("Action & Adventure (TV)", "10759"),
                Pair("Adventure", "12"),
                Pair("Animation", "16"),
                Pair("Comedy", "35"),
                Pair("Crime", "80"),
                Pair("Documentary", "99"),
                Pair("Drama", "18"),
                Pair("Family", "10751"),
                Pair("Fantasy", "14"),
                Pair("History", "36"),
                Pair("Horror", "27"),
                Pair("Music", "10402"),
                Pair("Mystery", "9648"),
                Pair("Romance", "10749"),
                Pair("Sci-Fi", "878"),
                Pair("Sci-Fi & Fantasy (TV)", "10765"),
                Pair("Thriller", "53"),
                Pair("War", "10752"),
                Pair("Western", "37"),
            ),
        )

    fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Type applies to browse; ignored in multi-search"),
        TypeFilter(),
        SortFilter(),
        GenreFilter(),
    )

    fun selectedType(filters: AnimeFilterList): String = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart() ?: "movie"

    fun selectedSort(filters: AnimeFilterList, mediaType: String): String {
        val raw = filters.firstInstanceOrNull<SortFilter>()?.toUriPart() ?: "popularity.desc"
        return if (raw == "date_desc") {
            if (mediaType == "tv") "first_air_date.desc" else "primary_release_date.desc"
        } else {
            raw
        }
    }

    fun selectedGenre(filters: AnimeFilterList): String = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty()
}
