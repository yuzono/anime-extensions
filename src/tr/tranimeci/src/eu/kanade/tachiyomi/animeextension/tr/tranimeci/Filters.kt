package eu.kanade.tachiyomi.animeextension.tr.tranimeci

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import okhttp3.HttpUrl

interface UrlFilter {
    fun addTo(url: HttpUrl.Builder)
}

open class SelectFilter(
    name: String,
    private val parameter: String,
    private val options: List<Pair<String, String>>,
) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()),
    UrlFilter {
    override fun addTo(url: HttpUrl.Builder) {
        val value = options[state].second
        if (value.isNotEmpty()) url.addQueryParameter(parameter, value)
    }
}

class GenreCheckBox(name: String, val slug: String) : AnimeFilter.CheckBox(name)

class GenreFilter(genres: List<GenreDto>) :
    AnimeFilter.Group<GenreCheckBox>("Kategoriler", genres.map { GenreCheckBox(it.name, it.slug) }),
    UrlFilter {
    override fun addTo(url: HttpUrl.Builder) {
        val slugs = state.filter { it.state }.joinToString(",") { it.slug }
        if (slugs.isNotEmpty()) url.addQueryParameter("genre", slugs)
    }
}

private val SORTS = listOf(
    "Popülerlik" to "popular",
    "En Yüksek Puan" to "rating",
    "En Yeni" to "newest",
    "A → Z" to "alpha",
)

private val STATUSES = listOf(
    "Tümü" to "",
    "Devam Ediyor" to "ONGOING",
    "Tamamlandı" to "COMPLETED",
    "Yakında" to "UPCOMING",
)

private val TYPES = listOf(
    "Tümü" to "",
    "TV" to "TV",
    "Film" to "MOVIE",
    "OVA" to "OVA",
    "ONA" to "ONA",
    "Özel" to "SPECIAL",
)

private val RATINGS = listOf("Hepsi" to "") + (6..9).map { "$it+" to it.toString() }

private const val FIRST_YEAR = 1980

/** The genres and studios come with the site's catalog, so they're [catalog]'s once a listing was loaded. */
fun buildFilterList(catalog: CatalogFiltersDto?): AnimeFilterList {
    val filters = mutableListOf<AnimeFilter<*>>(
        SelectFilter("Sırala", "sort", SORTS),
        SelectFilter("Durum", "status", STATUSES),
        SelectFilter("Tür (Format)", "type", TYPES),
        SelectFilter("Minimum puan", "rating", RATINGS),
    )
    if (catalog == null) {
        filters += AnimeFilter.Separator()
        filters += AnimeFilter.Header("Kategori, stüdyo ve yıl için \"Sıfırla\" düğmesine basın")
    } else {
        val years = (catalog.currentYear downTo FIRST_YEAR).map { it.toString() to it.toString() }
        filters += SelectFilter("Stüdyo", "studio", listOf("Tüm stüdyolar" to "") + catalog.studios.map { it.name to it.name })
        filters += SelectFilter("Başlangıç yılı", "yearFrom", listOf("Tümü" to "") + years)
        filters += SelectFilter("Bitiş yılı", "yearTo", listOf("Tümü" to "") + years)
        filters += GenreFilter(catalog.genres)
    }
    return AnimeFilterList(filters)
}
