package eu.kanade.tachiyomi.animeextension.en.animeheaven

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

object Filters {

    class GenreFilter :
        AnimeFilter.Select<String>(
            "Genre / Tag",
            GENRES.map { it.first }.toTypedArray(),
        ) {
        val selectedValue get() = GENRES[state].second
    }

    private val GENRES = listOf(
        "All" to "",
        "Action" to "Action",
        "Adventure" to "Adventure",
        "Based On A Light Novel" to "Based On A Light Novel",
        "Based On A Manga" to "Based On A Manga",
        "Comedy" to "Comedy",
        "Cyberpunk" to "Cyberpunk",
        "Demons" to "Demons",
        "Drama" to "Drama",
        "Ecchi" to "Ecchi",
        "Family Friendly" to "Family Friendly",
        "Fantasy" to "Fantasy",
        "Game Elements" to "Game Elements",
        "Harem" to "Harem",
        "Historical" to "Historical",
        "Horror" to "Horror",
        "Isekai" to "Isekai",
        "Japanese Mythology" to "Japanese Mythology",
        "Josei" to "Josei",
        "Magic" to "Magic",
        "Martial Arts" to "Martial Arts",
        "Mecha" to "Mecha",
        "Military" to "Military",
        "Music" to "Music",
        "Mystery" to "Mystery",
        "Ninja" to "Ninja",
        "Parody" to "Parody",
        "Psychological" to "Psychological",
        "Reincarnation" to "Reincarnation",
        "Revenge" to "Revenge",
        "Rivalries" to "Rivalries",
        "Romance" to "Romance",
        "Samurai" to "Samurai",
        "School Life" to "School Life",
        "Sci-Fi" to "Sci Fi",
        "Seinen" to "Seinen",
        "Shoujo" to "Shoujo",
        "Shounen" to "Shounen",
        "Slice of Life" to "Slice Of Life",
        "Space" to "Outer Space",
        "Sports" to "Sports",
        "Superpowers" to "Superpowers",
        "Supernatural" to "Supernatural",
        "Thriller" to "Thriller",
        "Vampires" to "Vampires",
    )
}
