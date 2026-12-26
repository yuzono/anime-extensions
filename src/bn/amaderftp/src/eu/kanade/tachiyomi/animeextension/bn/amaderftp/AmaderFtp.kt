package eu.kanade.tachiyomi.animeextension.bn.amaderftp

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.multisrc.jellyfin.ItemListDto
import eu.kanade.tachiyomi.multisrc.jellyfin.Jellyfin
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

@Source
abstract class AmaderFtp : Jellyfin() {
    override val defaultUsername = "user"
    override val defaultPassword = "1234"
    override val hasCustomAuthSettings = true

    private val genres = OptionsCache("pref_cached_genres", emptyList()) { server ->
        ensureLoggedIn()
        val url = "$server/Genres".toHttpUrl().newBuilder()
            .addQueryParameter("Recursive", "true")
            .addQueryParameter("IncludeItemTypes", "Movie,Series")
            .build()
        client.get(url).parseAs<ItemListDto>(json).items
            .map { it.name to it.id }
            .sortedBy { it.first }
    }

    override fun getFilterList() = AnimeFilterList(
        buildList {
            add(CategoryFilter(CATEGORIES))
            add(SortFilter())
            if (!genres.isLoaded) add(AnimeFilter.Header("Press 'Reset' to load the genres"))
            add(GenreFilter(genres.get()))
        },
    )

    override fun applyFilter(builder: HttpUrl.Builder, filter: AnimeFilter<*>) {
        when (filter) {
            is GenreFilter -> {
                val ids = filter.state.filter { it.state }.map { it.id }
                if (ids.isNotEmpty()) builder.setQueryParameter("GenreIds", ids.joinToString(","))
            }

            else -> super.applyFilter(builder, filter)
        }
    }

    private class GenreFilter(genres: List<Pair<String, String>>) : AnimeFilter.Group<GenreCheckBox>("Genres", genres.map { GenreCheckBox(it.first, it.second) })

    private class GenreCheckBox(name: String, val id: String) : AnimeFilter.CheckBox(name)

    companion object {
        private val CATEGORIES = listOf(
            "All" to "",
            "ENGLISH" to "4f9a1aee122b0b1d02c34ba39f31e331",
            "HINDI" to "4146eee110de8dd20f0a48dd88ca9f44",
            "TV SERIES" to "ea34d9f8d8b815c9ee04e1b30418f93d",
            "ANIMATION" to "3c31655512f355224c80fb9d26b96a86",
            "BANGLA" to "9b9a8e2554388a4174be75fa66e0fd61",
            "DUBBED" to "5705248032de005e70b2bc776246006f",
            "TAMIL" to "5a4fc1fc9e647e37b145a379afc74171",
            "3D MOVIES" to "162206c46a6e4cafcbeb6afe0bcabd05",
        )
    }
}
