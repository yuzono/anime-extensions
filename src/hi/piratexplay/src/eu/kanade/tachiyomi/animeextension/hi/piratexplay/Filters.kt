package eu.kanade.tachiyomi.animeextension.hi.piratexplay

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

class PathFilter(name: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(name, arrayOf("<select>") + vals.map { it.first }) {
    fun toUriPart() = if (state == 0) "" else vals[state - 1].second
}

object PirateXPlayFilters {
    val CATEGORIES = arrayOf(
        "Series" to "category/series",
        "Movies" to "category/movie",
        "Popular" to "category/popular",
        "Top airing" to "category/top-airing",
        "Ongoing" to "category/ongoing",
        "Complete" to "category/complete",
        "Anime" to "category/anime",
        "Cartoon" to "category/cartoon",
        "Netflix Kids" to "category/netflix-kids",
    )

    val LANGUAGES = arrayOf(
        "Hindi" to "language/hindi",
        "Fan Hindi" to "language/fan-hindi",
        "Tamil" to "language/tamil",
        "Telugu" to "language/telugu",
        "Malayalam" to "language/malayalam",
        "Kannada" to "language/kannada",
        "Bengali" to "language/bengali",
        "Marathi" to "language/marathi",
        "Urdu" to "language/urdu",
        "English" to "language/english",
        "Japanese" to "language/japanese",
        "Korean" to "language/korean",
        "Chinese" to "language/chinese",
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
        "Martial Art" to "genre/martial-art",
        "Mystery" to "genre/mystery",
        "Romance" to "genre/romance",
        "Sci-Fi" to "genre/sci-fi",
        "Sci-Fi & Fantasy" to "genre/sci-fi-fantasy",
        "Superhero" to "genre/superhero",
        "Thriller" to "genre/thriller",
        "War" to "genre/war",
    )
}
