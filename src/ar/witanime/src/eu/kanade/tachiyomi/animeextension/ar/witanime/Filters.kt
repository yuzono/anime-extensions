package eu.kanade.tachiyomi.animeextension.ar.witanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import okhttp3.HttpUrl

open class UriPartFilter(
    name: String,
    private val param: String,
    private val vals: List<Pair<String, String>>,
) : AnimeFilter.Select<String>(name, vals.map { it.first }.toTypedArray()) {
    fun addTo(url: HttpUrl.Builder) {
        vals[state].second.takeIf { it.isNotEmpty() }?.let { url.addQueryParameter(param, it) }
    }
}

class GenreCheckBox(name: String, val value: String) : AnimeFilter.CheckBox(name)

class GenreFilter :
    AnimeFilter.Group<GenreCheckBox>(
        "التصنيفات",
        GENRES.map { GenreCheckBox(it.first, it.second) },
    ) {
    fun addTo(url: HttpUrl.Builder) {
        state.filter { it.state }.forEach { url.addQueryParameter("genres[]", it.value) }
    }
}

class YearFilter : AnimeFilter.Text("السنة")

// Movies have their own listing, which takes only the sort, year, version, country and genre filters.
class TypeFilter : UriPartFilter("النوع", "type", TYPES) {
    val isMovie get() = state == TYPES.lastIndex
}

fun getFilters() = AnimeFilterList(
    AnimeFilter.Header("يتم تجاهل التصفية عند البحث بالاسم"),
    UriPartFilter("الترتيب", "sort", SORTS),
    UriPartFilter("الحالة", "status", STATUSES),
    TypeFilter(),
    UriPartFilter("الموسم", "season", SEASONS),
    YearFilter(),
    UriPartFilter("النسخة", "version", VERSIONS),
    UriPartFilter("البلد", "country", COUNTRIES),
    UriPartFilter("المصدر", "source", SOURCES),
    GenreFilter(),
)

private val SORTS = listOf(
    "الأكثر مشاهدة" to "Most Viewed",
    "الأعلى تقييمًا" to "Top Rated",
    "A-Z" to "A-Z",
    "Z-A" to "Z-A",
)

private val STATUSES = listOf(
    "الكل" to "",
    "مستمر" to "ongoing",
    "مكتمل" to "completed",
    "قادم" to "upcoming",
)

private val TYPES = listOf(
    "الكل" to "",
    "TV" to "TV",
    "TV Short" to "TV Short",
    "OVA" to "OVA",
    "ONA" to "ONA",
    "Special" to "Special",
    "Music" to "Music",
    "PV" to "PV",
    "CM" to "CM",
    "فيلم" to "",
)

private val SEASONS = listOf(
    "الكل" to "",
    "الربيع" to "spring",
    "الصيف" to "summer",
    "الخريف" to "fall",
    "الشتاء" to "winter",
)

private val VERSIONS = listOf(
    "الكل" to "",
    "مترجم" to "sub",
    "مدبلج" to "dub",
    "مترجم ومدبلج" to "both",
)

private val COUNTRIES = listOf(
    "الكل" to "",
    "اليابان" to "JP",
    "الصين" to "CN",
    "كوريا الجنوبية" to "KR",
    "الولايات المتحدة" to "US",
)

private val SOURCES = listOf(
    "الكل" to "",
    "مانجا" to "Manga",
    "مانجا ويب" to "Web Manga",
    "رواية خفيفة" to "Light Novel",
    "رواية" to "Novel",
    "رواية ويب" to "Web Novel",
    "رواية مرئية" to "Visual Novel",
    "ويبتون" to "Webtoon",
    "كتاب" to "Book",
    "لعبة" to "Game",
    "أنمي" to "Anime",
    "قصة أصلية" to "Original",
    "أغنية" to "Music",
    "وسائط متعددة" to "Mixed Media",
    "أخرى" to "Other",
)

private val GENRES = listOf(
    "CGDCT" to "cgdct",
    "أساطير" to "mythology",
    "أطفال" to "kids",
    "أكشن" to "action",
    "إيتشي" to "ecchi",
    "إيسكاي" to "isekai",
    "استراتيجي" to "strategy-game",
    "الخارج عن المألوف" to "avant-garde",
    "السفر عبر الزمن" to "time-travel",
    "بقاء" to "survival",
    "بيسبول" to "baseball",
    "تاريخي" to "historical",
    "تحري" to "detective",
    "تشويق" to "suspense",
    "تعليمي" to "educational",
    "تناسخ" to "reincarnation",
    "تنس" to "tennis",
    "جوسيه" to "josei",
    "حريم" to "harem",
    "حريم عكسي" to "reverse-harem",
    "حيوانات أليفة" to "pets",
    "خارق للطبيعة" to "supernatural",
    "خيال" to "fantasy",
    "خيال علمي" to "sci-fi",
    "دراما" to "drama",
    "دموي" to "gore",
    "رعب" to "horror",
    "رماية بالقوس" to "archery",
    "رومانسي" to "romance",
    "رياضات قتالية" to "combat-sports",
    "رياضة السيارات" to "motorsport",
    "رياضي" to "sports",
    "زومبي" to "zombies",
    "ساخر" to "parody",
    "ساموراي" to "samurai",
    "سحر" to "magic",
    "سينين" to "seinen",
    "شريحة من الحياة" to "slice-of-life",
    "شوجو" to "shoujo",
    "شونين" to "shounen",
    "طبي" to "medical",
    "طعام راقي" to "gourmet",
    "طيران" to "aviation",
    "عسكري" to "military",
    "غموض" to "mystery",
    "فتيات سحرية" to "mahou-shoujo",
    "فضاء" to "space",
    "فنون الأداء" to "performing-arts",
    "فنون بصرية" to "visual-arts",
    "فنون قتالية" to "martial-arts",
    "قطط" to "cats",
    "قوى خارقة" to "super-power",
    "كرة الريشة" to "badminton",
    "كرة السلة" to "basketball",
    "كرة الطائرة" to "volleyball",
    "كرة قدم" to "soccer",
    "كوميديا" to "comedy",
    "لعبة فيديو" to "video-game",
    "ما بعد نهاية العالم" to "post-apocalyptic",
    "مدرسي" to "school",
    "مصاصي الدماء" to "vampire",
    "مغامرة" to "adventure",
    "مهني" to "workplace",
    "موسيقى" to "music",
    "ميكا" to "mecha",
    "نفسي" to "psychological",
)
