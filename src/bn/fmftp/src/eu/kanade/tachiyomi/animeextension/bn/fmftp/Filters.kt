package eu.kanade.tachiyomi.animeextension.bn.fmftp

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object Filters {

    class Library(val name: String, val contentType: String, val id: String = "")

    private val libraries = listOf(
        Library("None", "movies"),
        Library("Movies: Bollywood", "movies", "1"),
        Library("Movies: Hollywood", "movies", "2"),
        Library("Movies: Indian Bangla", "movies", "7"),
        Library("Movies: Tamil", "movies", "8"),
        Library("Movies: Horror", "movies", "6"),
        Library("Movies: Hindi dubbed", "movies", "5"),
        Library("Movies: Korean", "movies", "4"),
        Library("Movies: Animation", "movies", "3"),
        Library("TV Shows: Turkish Tv Series", "tv-shows", "13"),
        Library("TV Shows: Bangla Tv Series", "tv-shows", "12"),
        Library("TV Shows: Korean Tv Series", "tv-shows", "11"),
        Library("TV Shows: Indian Tv Series", "tv-shows", "10"),
        Library("TV Shows: English Tv Series", "tv-shows", "9"),
    )

    class LibraryFilter : AnimeFilter.Select<String>("Library", libraries.map { it.name }.toTypedArray()) {
        val selected: Library
            get() = libraries[state]
    }

    fun getFilterList() = AnimeFilterList(LibraryFilter())
}
