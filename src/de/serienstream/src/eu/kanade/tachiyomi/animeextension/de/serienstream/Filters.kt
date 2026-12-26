package eu.kanade.tachiyomi.animeextension.de.serienstream

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

class GenreFilter :
    AnimeFilter.Select<String>(
        "Genre",
        GENRES.map { it.first }.toTypedArray(),
    ) {
    fun toUriPart() = GENRES[state].second
}

fun getSerienstreamFilters() = AnimeFilterList(
    AnimeFilter.Header("Das Genre wird bei einer Textsuche ignoriert."),
    GenreFilter(),
)

private val GENRES = listOf(
    "<Auswählen>" to "",
    "Abenteuer" to "abenteuer",
    "Action" to "action",
    "Animation" to "animation",
    "Anime" to "anime",
    "Comedy" to "comedy",
    "Dokumentation" to "dokumentation",
    "Doku-Soap" to "dokusoap",
    "Drama" to "drama",
    "Dramedy" to "dramedy",
    "Familie" to "familie",
    "Fantasy" to "fantasy",
    "Historie" to "history",
    "Horror" to "horror",
    "Jugend" to "jugend",
    "K-Drama" to "k-drama",
    "Kinderserie" to "kinderserie",
    "Krankenhausserie" to "krankenhaus",
    "Krimi" to "krimi",
    "Mystery" to "mystery",
    "Reality TV" to "reality-tv",
    "Romantik" to "romantik",
    "Science Fiction" to "science-fiction",
    "Sitcom" to "sitcom",
    "Telenovela" to "telenovela",
    "Thriller" to "thriller",
    "True Crime" to "true-crime",
    "Western" to "western",
    "Zeichentrick" to "zeichentrick",
)
