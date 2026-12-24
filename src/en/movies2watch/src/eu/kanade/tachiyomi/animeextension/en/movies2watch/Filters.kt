package eu.kanade.tachiyomi.animeextension.en.movies2watch

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import java.util.Calendar

object Filters {
    open class UriPartFilter(
        displayName: String,
        private val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    class TypeFilter :
        UriPartFilter(
            "Type",
            arrayOf(
                Pair("All", "all"),
                Pair("Movie", "movie"),
                Pair("TV Series", "series"),
            ),
        )

    class GenreFilter :
        UriPartFilter(
            "Genre",
            arrayOf(
                Pair("All genres", ""),
                Pair("Drama", "1"),
                Pair("Comedy", "2"),
                Pair("Thriller", "11"),
                Pair("Documentary", "13"),
                Pair("Horror", "10"),
                Pair("Romance", "7"),
                Pair("Action", "8"),
                Pair("Crime", "5"),
                Pair("Mystery", "14"),
                Pair("Adventure", "9"),
                Pair("TV Movie", "19"),
                Pair("Family", "16"),
                Pair("Science Fiction", "15"),
                Pair("Animation", "17"),
                Pair("Fantasy", "12"),
                Pair("Music", "18"),
                Pair("History", "3"),
                Pair("War", "4"),
                Pair("Western", "6"),
                Pair("Sci-Fi & Fantasy", "20"),
                Pair("Action & Adventure", "21"),
                Pair("Reality", "24"),
                Pair("Kids", "26"),
                Pair("War & Politics", "22"),
                Pair("Talk", "23"),
                Pair("Soap", "27"),
                Pair("News", "28"),
                Pair("Musical", "25"),
            ),
        )

    class CountryFilter :
        UriPartFilter(
            "Country",
            arrayOf(
                Pair("All countries", ""),
                Pair("United States of America", "1"),
                Pair("United Kingdom", "6"),
                Pair("France", "4"),
                Pair("Canada", "25"),
                Pair("Japan", "10"),
                Pair("Germany", "2"),
                Pair("Italy", "18"),
                Pair("India", "12"),
                Pair("Spain", "26"),
                Pair("South Korea", "29"),
                Pair("Australia", "21"),
                Pair("Hong Kong", "27"),
                Pair("China", "58"),
                Pair("Belgium", "45"),
                Pair("Sweden", "3"),
                Pair("Mexico", "16"),
                Pair("Netherlands", "13"),
                Pair("Poland", "28"),
                Pair("Ireland", "34"),
                Pair("Denmark", "9"),
                Pair("Brazil", "30"),
                Pair("Turkey", "52"),
                Pair("Philippines", "19"),
                Pair("Argentina", "38"),
                Pair("Romania", "75"),
                Pair("Switzerland", "11"),
                Pair("Norway", "24"),
                Pair("Taiwan", "39"),
                Pair("Russia", "70"),
                Pair("Thailand", "51"),
                Pair("South Africa", "50"),
                Pair("Finland", "23"),
                Pair("Indonesia", "64"),
                Pair("Austria", "7"),
                Pair("New Zealand", "56"),
                Pair("Hungary", "17"),
                Pair("Czech Republic", "74"),
                Pair("Israel", "41"),
                Pair("Greece", "37"),
                Pair("Portugal", "14"),
                Pair("Chile", "85"),
                Pair("Colombia", "90"),
                Pair("Nigeria", "43"),
                Pair("Ukraine", "71"),
                Pair("Singapore", "86"),
                Pair("Bulgaria", "36"),
                Pair("Iran", "42"),
                Pair("Vietnam", "66"),
                Pair("Malaysia", "93"),
                Pair("Iceland", "65"),
            ),
        )

    class YearFilter :
        UriPartFilter(
            "Release Year",
            arrayOf(Pair("All years", "")) +
                (Calendar.getInstance().get(Calendar.YEAR) downTo 1900).map { Pair(it.toString(), it.toString()) },
        )

    class RatingFilter :
        UriPartFilter(
            "Minimum Rating",
            arrayOf(
                Pair("Any rating", ""),
                Pair("5+ IMDb", "5"),
                Pair("6+ IMDb", "6"),
                Pair("7+ IMDb", "7"),
                Pair("8+ IMDb", "8"),
                Pair("9+ IMDb", "9"),
            ),
        )

    class SortFilter :
        UriPartFilter(
            "Sort By",
            arrayOf(
                Pair("Default", ""),
                Pair("Last updated", "updated"),
                Pair("IMDb rating", "rating"),
                Pair("Release year", "year"),
                Pair("Title", "title"),
            ),
        )

    class OrderFilter :
        UriPartFilter(
            "Order",
            arrayOf(
                Pair("Descending", "desc"),
                Pair("Ascending", "asc"),
            ),
        )
}
