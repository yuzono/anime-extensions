package eu.kanade.tachiyomi.animeextension.bn.roarzone

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.multisrc.jellyfin.Jellyfin
import keiyoushi.annotation.Source
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

@Source
abstract class RoarZone : Jellyfin() {
    override val defaultUsername = "Roarzone_guest"
    override val defaultPassword = ""

    private val genres = OptionsCache("pref_cached_genres", allOption) { server ->
        val url = "$server/Genres?Recursive=true&IncludeItemTypes=Movie,Series".toHttpUrl()
        allOption + fetchAllItems(url).map { it.name to it.id }
    }

    override fun getFilterList() = AnimeFilterList(
        buildList {
            if (!categories.isLoaded || !genres.isLoaded) add(AnimeFilter.Header("Press 'Reset' to load the categories and genres"))
            add(TypeFilter())
            add(CategoryFilter(categories.get()))
            add(GenreFilter(genres.get()))
            add(SortFilter())
        },
    )

    override fun applyFilter(builder: HttpUrl.Builder, filter: AnimeFilter<*>) {
        when (filter) {
            is TypeFilter -> builder.setQueryParameter("IncludeItemTypes", filter.toValue())

            is GenreFilter -> if (filter.toValue().isNotBlank()) builder.setQueryParameter("GenreIds", filter.toValue())

            else -> super.applyFilter(builder, filter)
        }
    }

    private class TypeFilter : AnimeFilter.Select<String>("Type", arrayOf("All", "Movies", "TV Shows")) {
        fun toValue() = when (state) {
            1 -> "Movie"
            2 -> "Series"
            else -> "Movie,Series"
        }
    }

    private class GenreFilter(private val genres: List<Pair<String, String>>) : AnimeFilter.Select<String>("Genre", genres.map { it.first }.toTypedArray()) {
        fun toValue() = genres[state].second
    }
}
