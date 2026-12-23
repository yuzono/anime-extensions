package eu.kanade.tachiyomi.animeextension.ru.anixart

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

class SortFilter :
    AnimeFilter.Sort(
        "Сортировка",
        arrayOf("По популярности", "По оценке", "По году"),
        Selection(0, true),
    ) {
    fun toApiValue(): Int = when (state?.index) {
        1 -> 1
        2 -> 2
        else -> 3
    }
}

class TypeFilter : AnimeFilter.Select<String>("Тип", arrayOf("Все", "Сериал", "Фильм", "OVA", "Спешл")) {
    fun toApiValue(): Int? = CATEGORY_IDS[state]

    companion object {
        private val CATEGORY_IDS = listOf(null, 1, 2, 3, 6)
    }
}

class StatusFilter : AnimeFilter.Select<String>("Статус", arrayOf("Все", "Вышел", "Выходит", "Анонс")) {
    fun toApiValue(): Int? = STATUS_IDS[state]

    companion object {
        private val STATUS_IDS = listOf(null, 1, 2, 3)
    }
}

abstract class CheckBoxGroupFilter(
    name: String,
    private val items: List<String>,
) : AnimeFilter.Group<CheckBoxVal>(name, items.map { CheckBoxVal(it) }) {
    fun selectedValues(): List<String> = items.filterIndexed { index, _ -> state[index].state }
}

class CheckBoxVal(name: String) : AnimeFilter.CheckBox(name)

class GenreFilter :
    CheckBoxGroupFilter(
        "Жанры",
        listOf(
            "cgdct",
            "авангард",
            "боевые искусства",
            "вампиры",
            "взрослые персонажи",
            "видеоигры",
            "военное",
            "выживание",
            "гарем",
            "гонки",
            "городское фэнтези",
            "гурман",
            "гэг-юмор",
            "детектив",
            "драма",
            "жестокость",
            "забота о детях",
            "игра с высокими ставками",
            "изобразительное искусство",
            "исторический",
            "исэкай",
            "иясикэй",
            "командный спорт",
            "комедия",
            "культура отаку",
            "любовный многоугольник",
            "медицина",
            "меха",
            "мифология",
            "музыка",
            "организованная преступность",
            "пародия",
            "повседневность",
            "приключения",
            "психологическое",
            "путешествие во времени",
            "работа",
            "реинкарнация",
            "романтика",
            "романтический подтекст",
            "самураи",
            "сверхъестественное",
            "спорт",
            "стратегические игры",
            "супер сила",
            "сэйнэн",
            "сёдзё",
            "сёнен",
            "сёнен-ай",
            "сёнэн",
            "тайна",
            "триллер",
            "удостоено наград",
            "ужасы",
            "фантастика",
            "фэнтези",
            "хулиганы",
            "школа",
            "шоу-бизнес",
            "экшен",
            "этти",
        ),
    )

class YearFromFilter : AnimeFilter.Text("Год от")

class YearToFilter : AnimeFilter.Text("Год до")
