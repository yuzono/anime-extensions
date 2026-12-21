package eu.kanade.tachiyomi.animeextension.hi.desidubanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

open class PathFilter(name: String, private val options: List<Pair<String, String>>) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val path get() = options[state].second
}

class LanguageFilter :
    PathFilter(
        "Language",
        listOf(
            "All" to "",
            "Hindi" to "tag/hindi",
            "Tamil" to "tag/tamil",
            "Telugu" to "tag/telugu",
            "Bengali" to "tag/bengali",
            "Malayalam" to "tag/malayalam",
            "Kannada" to "tag/kannada",
            "English" to "tag/english",
            "Japanese" to "tag/japanese",
        ),
    )

class GenreFilter :
    PathFilter(
        "Genre",
        listOf(
            "All" to "",
            "Action" to "genre/action",
            "Adventure" to "genre/adventure",
            "Comedy" to "genre/comedy",
            "Drama" to "genre/drama",
            "Fantasy" to "genre/fantasy",
            "Horror" to "genre/horror",
            "Isekai" to "genre/isekai",
            "Martial Arts" to "genre/martial-arts",
            "Mecha" to "genre/mecha",
            "Music" to "genre/music",
            "Mystery" to "genre/mystery",
            "Psychological" to "genre/psychological",
            "Romance" to "genre/romance",
            "Sci-Fi" to "genre/sci-fi",
            "Shounen" to "genre/shounen",
            "Slice of Life" to "genre/slice-of-life",
            "Sports" to "genre/sports",
            "Supernatural" to "genre/supernatural",
            "Suspense" to "genre/suspense",
        ),
    )

class SeasonFilter :
    PathFilter(
        "Season",
        listOf(
            "All" to "",
            "Winter" to "season/winter",
            "Spring" to "season/spring",
            "Summer" to "season/summer",
            "Fall" to "season/fall",
        ),
    )
