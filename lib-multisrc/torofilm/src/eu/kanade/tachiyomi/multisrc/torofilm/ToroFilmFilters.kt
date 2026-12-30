package eu.kanade.tachiyomi.multisrc.torofilm

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
    fun toUriPart() = vals[state].second
}

class TypeFilter : UriPartFilter("Type", arrayOf("Series" to "series", "Movies" to "movies"))

/** A `/category/<path>/` archive; it takes precedence over [TypeFilter]. */
class CategoryFilter(name: String, values: Array<Pair<String, String>>) : UriPartFilter(name, arrayOf("<select>" to "") + values)

object ToroFilmFilters {
    val LANGUAGES = arrayOf(
        "Hindi" to "language/hindi",
        "Tamil" to "language/tamil",
        "Telugu" to "language/telugu",
        "Malayalam" to "language/malayalam",
        "Kannada" to "language/kannada",
        "Bengali" to "language/bengali",
        "Marathi" to "language/marathi",
        "English" to "language/english",
        "Japanese" to "language/japanese",
    )

    val GENRES = arrayOf(
        "Action" to "genre/action",
        "Adventure" to "genre/adventure",
        "Animation" to "genre/animation",
        "Comedy" to "genre/comedy",
        "Crime" to "genre/crime",
        "Drama" to "genre/drama",
        "Family" to "genre/family",
        "Fantasy" to "genre/fantasy",
        "Horror" to "genre/horror",
        "Kids" to "genre/kids",
        "Mystery" to "genre/mystery",
        "Romance" to "genre/romance",
        "Sci-Fi" to "genre/sci-fi",
        "Thriller" to "genre/thriller",
    )

    val NETWORKS = arrayOf(
        "Cartoon Network" to "network/cartoon-network",
        "Crunchyroll" to "network/crunchyroll",
        "Disney" to "network/disney",
        "Disney Channel" to "network/disney-channel",
        "Hungama TV" to "network/hungama-tv",
        "Netflix" to "network/netflix",
        "Prime Video" to "network/prime-video",
        "Sony YAY!" to "network/sony-yay",
    )
}
