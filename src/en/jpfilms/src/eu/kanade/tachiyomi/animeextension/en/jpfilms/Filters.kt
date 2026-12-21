package eu.kanade.tachiyomi.animeextension.en.jpfilms

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object Filters {
    open class UriPartFilter(
        displayName: String,
        val parameter: String,
        private val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    class TypeFilter :
        UriPartFilter(
            "Type",
            "kind",
            arrayOf(
                "All" to "",
                "Movies" to "movie",
                "TV Series" to "tv-series",
            ),
        )

    class SortFilter :
        UriPartFilter(
            "Sort by",
            "sort",
            arrayOf(
                "Default" to "",
                "Recently added" to "latest",
                "Recently updated" to "updated",
                "Most viewed" to "views",
                "IMDb rating" to "imdb",
                "TMDB rating" to "tmdb",
                "Release year" to "year",
                "Title" to "title",
            ),
        )

    class GenreFilter :
        UriPartFilter(
            "Genre",
            "genre",
            arrayOf(
                "All" to "",
                "Action" to "action",
                "Action & Adventure" to "action-adventure",
                "Adventure" to "adventure",
                "Animation" to "animation",
                "Anime" to "anime",
                "Biography" to "biography",
                "Comedy" to "comedy",
                "Crime" to "crime",
                "Detective" to "detective",
                "Documentary" to "documentary",
                "Drama" to "drama",
                "Family" to "familys",
                "Fantasy" to "fantasy",
                "Gay" to "gay",
                "History" to "history",
                "Horror" to "horror",
                "Jidaigeki" to "jidaigeki",
                "Music" to "music",
                "Musical" to "musical",
                "Mystery" to "mystery",
                "Pinku" to "pinku",
                "Romance" to "romance",
                "Sci-Fi & Fantasy" to "sci-fi-fantasy",
                "Science Fiction" to "science-fiction",
                "Short Film" to "short",
                "Silent Film" to "silent-film",
                "Soap" to "soap",
                "Sport" to "sport",
                "Stage Play" to "stage-play",
                "Thriller" to "thriller",
                "Tragedy" to "tragedy",
                "TV Movie" to "tv-movie",
                "War" to "war",
                "War & Politics" to "war-politics",
                "Western" to "western",
                "Yakuza" to "yakuza",
            ),
        )

    class CountryFilter :
        UriPartFilter(
            "Country",
            "country",
            arrayOf(
                "All" to "",
                "Japan" to "japan",
                "Australia" to "australia",
                "Canada" to "canada",
                "China" to "china",
                "Cuba" to "cuba",
                "Finland" to "finland",
                "France" to "france",
                "Germany" to "germany",
                "Hong Kong" to "hong-kong",
                "Iran" to "iran",
                "Italy" to "italy",
                "Malaysia" to "malaysia",
                "Mexico" to "mexico",
                "Netherlands" to "netherlands",
                "New Zealand" to "new-zealand",
                "Philippines" to "philippines",
                "Portugal" to "portugal",
                "Qatar" to "qatar",
                "Russia" to "russia",
                "Singapore" to "singapore",
                "South Korea" to "south-korea",
                "Soviet Union" to "soviet-union",
                "Spain" to "spain",
                "Sweden" to "sweden",
                "Switzerland" to "switzerland",
                "Taiwan" to "taiwan",
                "Thailand" to "thailand",
                "United Kingdom" to "united-kingdom",
                "United States" to "united-states",
                "Uzbekistan" to "uzbekistan",
                "Vietnam" to "vietnam",
            ),
        )

    class YearFilter : AnimeFilter.Text("Year")

    fun getFilterList() = AnimeFilterList(
        TypeFilter(),
        SortFilter(),
        GenreFilter(),
        CountryFilter(),
        YearFilter(),
    )
}
