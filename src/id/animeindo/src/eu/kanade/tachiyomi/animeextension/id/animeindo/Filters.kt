package eu.kanade.tachiyomi.animeextension.id.animeindo

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

fun getAnimeIndoFilters() = AnimeFilterList(
    QueryFilter("Urutkan", "sort", SORTS),
    QueryFilter("Tipe", "type", TYPES),
    QueryFilter("Genre", "genre", GENRES),
    // The site returns this year and everything after it
    QueryFilter("Rilis sejak", "release", YEARS),
    QueryFilter("Negara", "country", COUNTRIES),
)

class QueryFilter(
    name: String,
    val param: String,
    private val options: Array<Pair<String, String>>,
) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

private val SORTS = arrayOf(
    "Terpopuler" to "view",
    "Terbaru ditambahkan" to "created_at",
    "Paling disukai" to "like_count",
    "Rating tertinggi" to "vote_average",
    "Tanggal rilis" to "release_date",
    "Judul" to "title",
)

private val TYPES = arrayOf(
    "Semua" to "",
    "Movie" to "movie",
    "TV Show" to "tv",
)

private val GENRES = arrayOf(
    "Semua" to "",
    "Action" to "1",
    "Adventure" to "2",
    "Comedy" to "4",
    "Crime" to "5",
    "Drama" to "7",
    "Family" to "8",
    "Fantasy" to "9",
    "History" to "10",
    "Horror" to "11",
    "Music" to "12",
    "Mystery" to "13",
    "Romance" to "14",
    "Science Fiction" to "15",
    "TV Movie" to "16",
    "Thriller" to "17",
    "War" to "18",
    "Western" to "19",
)

private val YEARS = arrayOf(
    "Semua" to "",
    "2026" to "2026",
    "2025" to "2025",
    "2024" to "2024",
    "2023" to "2023",
    "2022" to "2022",
    "2021" to "2021",
    "2020" to "2020",
)

private val COUNTRIES = arrayOf(
    "Semua" to "",
    "Argentina" to "10",
    "Austria" to "14",
    "Belgium" to "22",
    "Brazil" to "31",
    "Canada" to "41",
    "China" to "48",
    "Denmark" to "62",
    "France" to "78",
    "Germany" to "86",
    "Italy" to "112",
    "Japan" to "114",
    "Mexico" to "146",
    "Netherlands" to "160",
    "Norway" to "173",
    "Poland" to "187",
    "Romania" to "191",
    "Russia" to "192",
    "South Korea" to "217",
    "Spain" to "218",
    "Sweden" to "224",
    "Thailand" to "231",
    "Turkey" to "238",
    "United Kingdom" to "249",
    "United States" to "250",
)
