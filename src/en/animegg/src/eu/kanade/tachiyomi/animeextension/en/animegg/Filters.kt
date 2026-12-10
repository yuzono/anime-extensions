package eu.kanade.tachiyomi.animeextension.en.animegg

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import okhttp3.HttpUrl

fun getFilters() = AnimeFilterList(
    SortFilter(),
    StatusFilter(),
    AnimeFilter.Separator(),
    AnimeFilter.Header("Genre ignores the filters above"),
    GenreFilter(),
)

open class UriPartFilter(name: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(name, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class SortFilter :
    UriPartFilter(
        "Sort by",
        arrayOf(
            "Popular" to "",
            "Newest" to "createdAt",
            "Alphabetical" to "sortLetter",
        ),
    ) {
    fun addTo(url: HttpUrl.Builder) {
        val sortBy = toUriPart().ifEmpty { return }
        url.addQueryParameter("sortBy", sortBy)
        url.addQueryParameter("sortDirection", if (sortBy == "sortLetter") "ASC" else "DESC")
    }
}

class StatusFilter :
    UriPartFilter(
        "Status",
        arrayOf(
            "Any" to "",
            "Ongoing" to "true",
            "Completed" to "false",
        ),
    ) {
    fun addTo(url: HttpUrl.Builder) {
        val ongoing = toUriPart().ifEmpty { return }
        url.addQueryParameter("ongoing", ongoing)
    }
}

class GenreFilter :
    UriPartFilter(
        "Genre",
        arrayOf(
            "Any" to "",
            *GENRES.map { it to it.lowercase() }.toTypedArray(),
        ),
    )

private val GENRES = listOf(
    "Action", "Adventure", "Cars", "Comedy", "Dementia", "Demons", "Drama", "Ecchi", "Fantasy", "Game",
    "Harem", "Historical", "Horror", "Isekai", "Josei", "Kids", "Magic", "Martial Arts", "Mecha", "Military",
    "Music", "Mystery", "Parody", "Police", "Psychological", "Romance", "Samurai", "School", "Sci-Fi", "Seinen",
    "Shoujo", "Shoujo Ai", "Shounen", "Shounen Ai", "Slice of Life", "Space", "Sports", "Super Power",
    "Supernatural", "Thriller", "Vampire", "Yaoi", "Yuri",
)
