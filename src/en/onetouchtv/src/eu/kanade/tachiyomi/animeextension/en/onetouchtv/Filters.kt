package eu.kanade.tachiyomi.animeextension.en.onetouchtv

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object Filters {
    open class SelectFilter(
        name: String,
        val parameter: String,
        private val options: List<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
        val selected get() = options[state].second
    }

    private class TypeFilter :
        SelectFilter(
            "Type",
            "type",
            listOf(
                "All" to "",
                "Drama" to "drama",
                "Movie" to "movie",
                "TV Show" to "tv show",
            ),
        )

    private class CountryFilter :
        SelectFilter(
            "Country",
            "country",
            listOf(
                "All" to "",
                "China" to "chinese",
                "Hong Kong" to "hong kong",
                "Japan" to "japanese",
                "Philippines" to "filipino",
                "Singapore" to "singapore",
                "South Korea" to "korean",
                "Taiwan" to "taiwanese",
                "Thailand" to "thai",
                "Other Asia" to "asia",
            ),
        )

    private class StatusFilter :
        SelectFilter(
            "Status",
            "status",
            listOf(
                "All" to "",
                "Ongoing" to "ongoing",
                "Completed" to "completed",
                "Upcoming" to "upcoming",
            ),
        )

    class YearFilter : AnimeFilter.Text("Year (e.g. 2024)")

    class Genre(name: String) : AnimeFilter.CheckBox(name)

    class GenreFilter : AnimeFilter.Group<Genre>("Genres (titles matching all)", GENRES.map(::Genre)) {
        val selected get() = state.filter { it.state }.joinToString(",") { it.name.lowercase() }
    }

    fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Text search ignores the filters"),
        TypeFilter(),
        CountryFilter(),
        StatusFilter(),
        YearFilter(),
        GenreFilter(),
    )

    private val GENRES = listOf(
        "Accident",
        "Action",
        "Adventure",
        "Amnesia",
        "Animal",
        "Animals",
        "Based On True Story",
        "Betrayal",
        "Biography",
        "BL",
        "Bodyguard",
        "Bromance",
        "Business",
        "Childhood",
        "Cohabitation",
        "Cold Man",
        "Comedy",
        "Conspiracy",
        "Corruption",
        "Crime",
        "Criminal",
        "Detective",
        "Disaster",
        "Documentary",
        "Drama",
        "Entertainment",
        "Family",
        "Fantasy",
        "Food",
        "Foreign",
        "Friendship",
        "Gangster",
        "Hidden Identity",
        "Historical",
        "Horror",
        "Investigation",
        "Jidai Geki",
        "Kidnapping",
        "Law",
        "Lesbian",
        "LGBTQ+",
        "Life",
        "Manga",
        "Martial Arts",
        "Mature",
        "Medical",
        "Melodrama",
        "Military",
        "Miniseries",
        "Murder",
        "Music",
        "Musical",
        "Mystery",
        "Novel",
        "Period",
        "Police",
        "Political",
        "Psychological",
        "Reality",
        "Reality Show",
        "Resurrection",
        "Revenge",
        "Rich Man",
        "Romance",
        "School",
        "Sci-Fi",
        "Serial Killer",
        "Short",
        "Sitcom",
        "Slice Of Life",
        "Sport",
        "Sports",
        "Supernatural",
        "Survival",
        "Suspense",
        "Teamwork",
        "Thriller",
        "Time Travel",
        "Tokusatsu",
        "Tragedy",
        "Trauma",
        "Vampire",
        "Variety",
        "Variety Show",
        "War",
        "Web Series",
        "Workplace",
        "Wuxia",
        "Youth",
        "Zombie",
    )
}
