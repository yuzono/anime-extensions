package eu.kanade.tachiyomi.animeextension.ru.aniliberty

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

class SortFilter :
    AnimeFilter.Sort(
        "Сортировка",
        arrayOf("Свежие", "По рейтингу", "По году"),
        Selection(0, false),
    ) {
    fun toApiValue(): String {
        val asc = state?.ascending == true
        return when (state?.index) {
            1 -> if (asc) "RATING_ASC" else "RATING_DESC"
            2 -> if (asc) "YEAR_ASC" else "YEAR_DESC"
            else -> if (asc) "FRESH_AT_ASC" else "FRESH_AT_DESC"
        }
    }
}

abstract class CheckBoxGroupFilter(
    name: String,
    private val items: List<Pair<String, String>>,
) : AnimeFilter.Group<CheckBoxVal>(name, items.map { CheckBoxVal(it.first) }) {
    fun selectedValues(): List<String> = items.filterIndexed { index, _ -> state[index].state }.map { it.second }
}

class CheckBoxVal(name: String) : AnimeFilter.CheckBox(name)

class TypeFilter :
    CheckBoxGroupFilter(
        "Тип",
        listOf(
            "ТВ" to "TV",
            "ONA" to "ONA",
            "WEB" to "WEB",
            "OVA" to "OVA",
            "OAD" to "OAD",
            "Фильм" to "MOVIE",
            "Дорама" to "DORAMA",
            "Спешл" to "SPECIAL",
        ),
    )

class StatusFilter :
    CheckBoxGroupFilter(
        "Статус",
        listOf(
            "Онгоинг" to "IS_ONGOING",
            "Не онгоинг" to "IS_NOT_ONGOING",
        ),
    )

class GenreFilter :
    CheckBoxGroupFilter(
        "Жанры",
        listOf(
            "Боевые искусства" to "15",
            "Вампиры" to "24",
            "Гарем" to "32",
            "Демоны" to "16",
            "Детектив" to "25",
            "Дзёсей" to "33",
            "Драма" to "8",
            "Игры" to "17",
            "Исекай" to "34",
            "Исторический" to "26",
            "Киберпанк" to "30",
            "Комедия" to "1",
            "Магия" to "18",
            "Меха" to "2",
            "Мистика" to "9",
            "Музыка" to "19",
            "Пародия" to "36",
            "Повседневность" to "10",
            "Приключения" to "27",
            "Психологическое" to "3",
            "Романтика" to "11",
            "Сверхъестественное" to "28",
            "Сёдзе" to "20",
            "Сёдзе-ай" to "31",
            "Сейнен" to "5",
            "Сёнен" to "4",
            "Спорт" to "12",
            "Супер сила" to "21",
            "Триллер" to "6",
            "Ужасы" to "13",
            "Фантастика" to "22",
            "Фэнтези" to "29",
            "Школа" to "7",
            "Экшен" to "14",
            "Этти" to "23",
        ),
    )

class YearFromFilter : AnimeFilter.Text("Год от")

class YearToFilter : AnimeFilter.Text("Год до")
