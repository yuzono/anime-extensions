package eu.kanade.tachiyomi.animeextension.en.goplay

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import okhttp3.HttpUrl

internal object GoPlayFilters {

    fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Browse filters (ignored when searching by text)"),
        TypeFilter(),
        ModeFilter(),
        ArtistFilter(),
    )

    fun applyTo(url: HttpUrl.Builder, filters: AnimeFilterList) {
        filters.filterIsInstance<QueryFilter>().forEach { it.applyTo(url) }
    }

    private interface QueryFilter {
        fun applyTo(url: HttpUrl.Builder)
    }

    private class TypeFilter :
        AnimeFilter.Select<String>(
            "Type",
            arrayOf("All Types", "Series", "Variety", "Movies"),
        ),
        QueryFilter {
        private val queryValues = arrayOf("", "1", "2", "3")

        override fun applyTo(url: HttpUrl.Builder) {
            queryValues[state].takeIf(String::isNotEmpty)?.let { url.addQueryParameter("type", it) }
        }
    }

    private class ModeFilter :
        AnimeFilter.Select<String>(
            "Mode",
            arrayOf("Default", "Mode 1", "Mode 2"),
        ),
        QueryFilter {
        private val queryValues = arrayOf("", "1", "2")

        override fun applyTo(url: HttpUrl.Builder) {
            queryValues[state].takeIf(String::isNotEmpty)?.let { url.addQueryParameter("mode", it) }
        }
    }

    private class ArtistFilter :
        AnimeFilter.Text("Artist TMDB ID"),
        QueryFilter {
        override fun applyTo(url: HttpUrl.Builder) {
            state.trim().takeIf(String::isNotEmpty)?.let { url.addQueryParameter("artist", it) }
        }
    }
}
