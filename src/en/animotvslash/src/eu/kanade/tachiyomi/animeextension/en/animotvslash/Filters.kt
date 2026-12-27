package eu.kanade.tachiyomi.animeextension.en.animotvslash

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import org.jsoup.nodes.Document

/** The choices only the site's own filter form lists. */
class SiteFilters(
    private val genres: List<Option>,
    private val seasons: List<Option>,
    private val studios: List<Option>,
) {
    class Option(val name: String, val slug: String)

    fun toFilters(): List<AnimeFilter<*>> = listOf(
        GenreFilter(genres),
        SeasonFilter(listOf(Option("Any", "")) + seasons),
        StudioFilter(studios),
    )

    companion object {
        fun from(document: Document): SiteFilters? {
            val form = document.selectFirst("form.abf") ?: return null
            val genres = form.select("input[name=\"genre[]\"]").mapNotNull { input ->
                val name = input.parent()?.selectFirst("span")?.text() ?: return@mapNotNull null
                Option(name, input.attr("value"))
            }

            // [["fall-2026","FALL 2026",60],...]
            fun options(field: String) = form.selectFirst("div[data-name=\"$field\"]")
                ?.parent()?.selectFirst("script.abf-data")?.data()
                ?.parseAs<List<JsonArray>>().orEmpty()
                .map { (slug, name) -> Option((name as JsonPrimitive).content, (slug as JsonPrimitive).content) }

            val seasons = options("season[]")
                .map { Option(it.name.lowercase().replaceFirstChar(Char::uppercase), it.slug) }
                .sortedWith(
                    compareByDescending<Option> { it.slug.substringAfterLast('-').toIntOrNull() ?: 0 }
                        .thenByDescending { SEASONS.indexOf(it.slug.substringBefore('-')) },
                )
            return SiteFilters(genres, seasons, options("studio[]"))
        }

        private val SEASONS = listOf("winter", "spring", "summer", "fall")
    }
}

private class Genre(name: String, val slug: String) : AnimeFilter.CheckBox(name)

private class GenreFilter(genres: List<SiteFilters.Option>) : AnimeFilter.Group<Genre>("Genres", genres.map { Genre(it.name, it.slug) })

private class SeasonFilter(private val seasons: List<SiteFilters.Option>) : AnimeFilter.Select<String>("Season", seasons.map { it.name }.toTypedArray()) {
    val slug get() = seasons[state].slug
}

// They all go in the url
private const val MAX_STUDIOS = 30

/** There are over 1600 studios, too many for a list. */
private class StudioFilter(private val studios: List<SiteFilters.Option>) : AnimeFilter.Text("Studio") {
    val slugs: List<String>
        get() {
            val name = state.trim().ifEmpty { return emptyList() }
            val matches = studios.filter { it.name.equals(name, ignoreCase = true) }
                .ifEmpty { studios.filter { it.name.contains(name, ignoreCase = true) } }
            if (matches.isEmpty()) throw Exception("No studio named \"$name\"")
            return matches.take(MAX_STUDIOS).map { it.slug }
        }
}

private open class QueryFilter(
    name: String,
    val parameter: String,
    private val options: List<Pair<String, String>>,
) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

private class StatusFilter : QueryFilter("Status", "status", anyOf("Ongoing", "Completed", "Upcoming", "Hiatus"))

private class TypeFilter : QueryFilter("Type", "type", anyOf("TV", "Movie", "OVA", "ONA", "Special", "Live Action", "Music"))

private class LanguageFilter : QueryFilter("Language", "sub", anyOf("Sub", "Dub", "RAW"))

private class OrderFilter :
    QueryFilter(
        "Order by",
        "order",
        listOf(
            "Popular" to "popular",
            "Latest update" to "update",
            "Latest added" to "latest",
            "Rating" to "rating",
            "A-Z" to "",
            "Z-A" to "titlereverse",
        ),
    )

private fun anyOf(vararg values: String) = listOf("Any" to "") + values.map { it to it }

internal fun filterList(siteFilters: SiteFilters?) = AnimeFilterList(
    listOf(OrderFilter(), StatusFilter(), TypeFilter(), LanguageFilter()) +
        (siteFilters?.toFilters() ?: listOf(AnimeFilter.Header("Press 'Reset' for genres, seasons and studios"))),
)

internal fun HttpUrl.Builder.addFilters(filters: AnimeFilterList) = apply {
    filters.firstInstanceOrNull<GenreFilter>()?.state
        ?.filter { it.state }
        ?.forEach { addQueryParameter("genre[]", it.slug) }
    filters.firstInstanceOrNull<SeasonFilter>()?.slug
        ?.takeIf(String::isNotEmpty)
        ?.let { addQueryParameter("season[]", it) }
    filters.firstInstanceOrNull<StudioFilter>()?.slugs
        ?.forEach { addQueryParameter("studio[]", it) }
    filters.filterIsInstance<QueryFilter>()
        .filter { it.value.isNotEmpty() }
        .forEach { addQueryParameter(it.parameter, it.value) }
}
