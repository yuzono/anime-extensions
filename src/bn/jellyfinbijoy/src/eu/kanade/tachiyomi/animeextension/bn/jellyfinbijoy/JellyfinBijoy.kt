package eu.kanade.tachiyomi.animeextension.bn.jellyfinbijoy

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.multisrc.jellyfin.Jellyfin
import keiyoushi.annotation.Source

@Source
abstract class JellyfinBijoy : Jellyfin() {
    override val defaultUsername = "bijoy"
    override val defaultPassword = ""

    override fun getFilterList() = AnimeFilterList(
        CategoryFilter(CATEGORIES),
        SortFilter(),
    )

    companion object {
        private val CATEGORIES = listOf(
            "All" to "",
            "Movies (Anime)" to "9403711afa65061e9967086eac702a66",
            "Movies (Asian)" to "27dcfec804e37e6fb3104d8f631ea57f",
            "Movies (English)" to "6bb2c3ec9d67c18652f0dab47bd9ee2e",
            "Movies (Foreign)" to "ac15933b5a8f0721ce5f929f1cc3668e",
            "Movies (Indian)" to "76c327c29a53c7380a05858d7c871402",
            "TV Shows (Anime)" to "2b150b1b7dc3b96f450a420ce95c2cd2",
            "TV Shows (Asian)" to "2dfef46d25ad65cf8fc4b0d882567a25",
            "TV Shows (English)" to "58b107e1ff3124b9a07ffb3501cc89f2",
            "TV Shows (Foreign)" to "93f4cc54b483a044f40a25eae8b005aa",
            "TV Shows (Indian)" to "83f92a8e94d2e1a200fa9d5399a801f6",
        )
    }
}
