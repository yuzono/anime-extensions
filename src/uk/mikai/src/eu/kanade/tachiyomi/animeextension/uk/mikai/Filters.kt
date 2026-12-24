package eu.kanade.tachiyomi.animeextension.uk.mikai

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

class SortFilter :
    AnimeFilter.Sort(
        "Сортування",
        arrayOf("Оновлення", "Абетка", "Рейтинг", "Рік"),
        Selection(0, false),
    ) {
    fun toQuery(): Pair<String, String> {
        val order = if (state?.ascending == true) "asc" else "desc"
        val field = when (state?.index) {
            1 -> "name"
            2 -> "mal_rating"
            3 -> "year"
            else -> "updated"
        }
        return field to order
    }
}

abstract class CheckBoxGroupFilter(
    name: String,
    private val items: List<Pair<String, String>>,
) : AnimeFilter.Group<CheckBoxVal>(name, items.map { CheckBoxVal(it.second) }) {
    fun selectedValues(): List<String> = items.filterIndexed { index, _ -> state[index].state }.map { it.first }
}

class CheckBoxVal(name: String) : AnimeFilter.CheckBox(name)

class FormatFilter :
    CheckBoxGroupFilter(
        "Тип",
        listOf(
            "tv" to "ТБ-серіал",
            "movie" to "Фільм",
            "ova" to "OVA",
            "ona" to "ONA",
            "special" to "Спешл",
        ),
    )

class GenreFilter :
    CheckBoxGroupFilter(
        "Жанри",
        listOf(
            "adventure" to "пригоди",
            "action" to "екшн",
            "comedy" to "комедія",
            "drama" to "драма",
            "ecchi" to "еччі",
            "fantasy" to "фентезі",
            "horror" to "жахи",
            "isekai" to "ісекай",
            "mahou shoujo" to "чарівниці",
            "mecha" to "меха",
            "music" to "музика",
            "mystery" to "детектив",
            "psychological" to "психологічне",
            "romance" to "романтика",
            "sci-fi" to "наукова фантастика",
            "slice of life" to "повсякденність",
            "sports" to "спорт",
            "supernatural" to "надприродне",
            "thriller" to "трилер",
        ),
    )

class YearFromFilter : AnimeFilter.Text("Рік від")

class YearToFilter : AnimeFilter.Text("Рік до")
