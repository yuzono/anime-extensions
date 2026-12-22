package eu.kanade.tachiyomi.animeextension.en.anisnatch

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

open class QueryFilter(name: String, val key: String, private val options: List<Pair<String, String>>) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

class SortFilter : QueryFilter("Sort by", "sort", SORT)

class GenreFilter : QueryFilter("Genre", "genresActive", GENRES)

class TypeFilter : QueryFilter("Type", "type", TYPES)

class StatusFilter : QueryFilter("Status", "status", STATUS)

class RatedFilter : QueryFilter("Rating", "rated", RATED)

class LanguageFilter : QueryFilter("Language", "language", LANGUAGE)

private val SORT = listOf(
    "Default" to "default",
    "Recently Added" to "recently",
    "Score" to "score",
    "Name A-Z" to "a-z",
    "Newest" to "newest",
    "Oldest" to "oldest",
    "Popularity" to "popularity",
)

private val GENRES = listOf(
    "All" to "",
    "Action" to "0",
    "Adult Cast" to "1",
    "Adventure" to "2",
    "Anthropomorphic" to "3",
    "Avant Garde" to "4",
    "Award Winning" to "5",
    "Boys Love" to "6",
    "CGDCT" to "7",
    "Childcare" to "8",
    "Combat Sports" to "9",
    "Comedy" to "10",
    "Crossdressing" to "11",
    "Delinquents" to "12",
    "Detective" to "13",
    "Drama" to "14",
    "Ecchi" to "15",
    "Educational" to "16",
    "Erotica" to "17",
    "Fantasy" to "18",
    "Gag Humor" to "19",
    "Girls Love" to "20",
    "Gore" to "21",
    "Gourmet" to "22",
    "Harem" to "23",
    "Hentai" to "24",
    "High Stakes Game" to "25",
    "Historical" to "26",
    "Horror" to "27",
    "Idols (Female)" to "28",
    "Idols (Male)" to "29",
    "Isekai" to "30",
    "Iyashikei" to "31",
    "Josei" to "32",
    "Kids" to "33",
    "Love Polygon" to "34",
    "Love Status Quo" to "35",
    "Magical Sex Shift" to "36",
    "Mahou Shoujo" to "37",
    "Martial Arts" to "38",
    "Mecha" to "39",
    "Medical" to "40",
    "Military" to "41",
    "Music" to "42",
    "Mystery" to "43",
    "Mythology" to "44",
    "Organized Crime" to "45",
    "Otaku Culture" to "46",
    "Parody" to "47",
    "Performing Arts" to "48",
    "Pets" to "49",
    "Psychological" to "50",
    "Racing" to "51",
    "Reincarnation" to "52",
    "Reverse Harem" to "53",
    "Romance" to "54",
    "Samurai" to "55",
    "School" to "56",
    "Sci-Fi" to "57",
    "Seinen" to "58",
    "Shoujo" to "59",
    "Shounen" to "60",
    "Showbiz" to "61",
    "Slice of Life" to "62",
    "Space" to "63",
    "Sports" to "64",
    "Strategy Game" to "65",
    "Super Power" to "66",
    "Supernatural" to "67",
    "Survival" to "68",
    "Suspense" to "69",
    "Team Sports" to "70",
    "Time Travel" to "71",
    "Urban Fantasy" to "72",
    "Vampire" to "73",
    "Video Game" to "74",
    "Villainess" to "75",
    "Visual Arts" to "76",
    "Workplace" to "77",
)

private val TYPES = listOf(
    "All" to "",
    "Movie" to "1",
    "TV" to "2",
    "OVA" to "3",
    "ONA" to "4",
    "Special" to "5",
    "Music" to "6",
)

private val STATUS = listOf(
    "All" to "",
    "Finished Airing" to "1",
    "Currently Airing" to "2",
    "Not yet aired" to "3",
)

private val RATED = listOf(
    "All" to "",
    "G" to "1",
    "PG" to "2",
    "PG-13" to "3",
    "R" to "4",
    "R+" to "5",
    "Rx" to "6",
)

private val LANGUAGE = listOf(
    "All" to "",
    "SUB" to "1",
    "DUB" to "2",
)
