package eu.kanade.tachiyomi.animeextension.bn.fmftp

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object Filters {

    open class SelectFilter(
        displayName: String,
        private val options: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, options.map { it.first }.toTypedArray()) {
        val selected: String
            get() = options[state].second
    }

    class MovieLibraryFilter :
        SelectFilter(
            "Movies",
            arrayOf(
                "None" to "",
                "Bollywood" to "1",
                "Hollywood" to "2",
                "Indian Bangla" to "7",
                "Tamil" to "8",
                "Horror" to "6",
                "Hindi dubbed" to "5",
                "Korean" to "4",
                "Animation" to "3",
            ),
        )

    class TvLibraryFilter :
        SelectFilter(
            "TV Shows",
            arrayOf(
                "None" to "",
                "Turkish Tv Series" to "13",
                "Bangla Tv Series" to "12",
                "korean Tv Series" to "11",
                "Indian Tv Series" to "10",
                "English tv series" to "9",
            ),
        )

    fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Use only one filter at a time"),
        MovieLibraryFilter(),
        TvLibraryFilter(),
    )
}
