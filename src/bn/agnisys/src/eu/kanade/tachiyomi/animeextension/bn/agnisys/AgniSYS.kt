package eu.kanade.tachiyomi.animeextension.bn.agnisys

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilter.Sort.Selection
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.jellyfin.ItemDto
import eu.kanade.tachiyomi.multisrc.jellyfin.ItemListDto
import eu.kanade.tachiyomi.multisrc.jellyfin.ItemType
import eu.kanade.tachiyomi.multisrc.jellyfin.Jellyfin
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

@Source
abstract class AgniSYS : Jellyfin() {
    override val defaultUsername = "vibe"
    override val defaultPassword = "121121"

    // ============================== Search ================================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        ensureLoggedIn()
        val parentId = filters.firstInstanceOrNull<LibraryFilter>()?.selectedId()?.takeIf { it.isNotBlank() }

        val url = baseItemsUrl((page - 1) * PAGE_SIZE, parentId).newBuilder().apply {
            if (query.isNotBlank()) setQueryParameter("SearchTerm", query)

            for (filter in filters) {
                when (filter) {
                    is GenreFilter -> filter.selectedGenre()?.let { setQueryParameter("Genres", it) }

                    is AgniSortFilter -> {
                        setQueryParameter("SortBy", filter.sortValue())
                        setQueryParameter("SortOrder", if (filter.isAscending()) "Ascending" else "Descending")
                    }

                    is YearFilter -> filter.state.trim().takeIf { it.isNotBlank() }?.let { setQueryParameter("Years", it) }

                    else -> {}
                }
            }
        }.build()
        return parseItemsPage(url, page)
    }

    private fun baseItemsUrl(startIndex: Int, parentId: String?): HttpUrl = "$baseUrl/Users/$userId/Items".toHttpUrl().newBuilder().apply {
        addQueryParameter("StartIndex", startIndex.toString())
        addQueryParameter("Limit", PAGE_SIZE.toString())
        addQueryParameter("ImageTypeLimit", "1")
        addQueryParameter("EnableImageTypes", "Primary")
        addQueryParameter("Fields", "Genres,Studios,Overview,ProductionYear,CommunityRating,OfficialRating")
        addQueryParameter("SortBy", "SortName")
        addQueryParameter("SortOrder", "Ascending")

        if (parentId != null) {
            addQueryParameter("ParentId", parentId)
            addQueryParameter("IncludeItemTypes", "Movie,Folder,BoxSet,Series")
        } else {
            addQueryParameter("Recursive", "true")
            addQueryParameter("IncludeItemTypes", "Movie,Series")
        }
    }.build()

    // Hides the tutorials, songs and playlists libraries from every listing
    override suspend fun parseItemsPage(url: HttpUrl, page: Int): AnimesPage {
        val fields = listOfNotNull(url.queryParameter("Fields")?.takeIf { it.isNotEmpty() }, "Path").joinToString(",")
        val withPath = url.newBuilder().setQueryParameter("Fields", fields).build()

        val items = client.get(withPath).parseAs<ItemListDto>(json)
        val animeList = items.items
            .filterNot { item -> item.path.orEmpty().split(PATH_SEPARATOR_REGEX).any { it.lowercase() in HIDDEN_FOLDERS } }
            .map { it.toSAnime(baseUrl) }
        return AnimesPage(animeList, PAGE_SIZE * page < items.totalRecordCount)
    }

    // ============================== Episodes ==============================

    override suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        if (anime.url.substringAfter('#', "").startsWith("series")) return super.fetchEpisodes(anime)

        ensureLoggedIn()
        val detailUrl = itemUrl(anime.url).addQueryParameter("Fields", EPISODE_FIELDS).build()
        val item = client.get(detailUrl).parseAs<ItemDto>(json)
        if (item.type != ItemType.Folder && item.type != ItemType.BoxSet) {
            return listOf(item.toEpisode())
        }

        val childrenUrl = "$baseUrl/Users/$userId/Items".toHttpUrl().newBuilder()
            .addQueryParameter("ParentId", item.id)
            .addQueryParameter("Recursive", "true")
            .addQueryParameter("IncludeItemTypes", "Movie")
            .addQueryParameter("SortBy", "SortName")
            .addQueryParameter("SortOrder", "Ascending")
            .addQueryParameter("Fields", EPISODE_FIELDS)
            .build()
        return fetchAllItems(childrenUrl, limit = 500)
            .mapIndexed { index, child ->
                child.toEpisode().apply {
                    // Each entry is a different movie: keep its title instead of the generic "Movie"
                    name = child.name
                    episode_number = (index + 1).toFloat()
                }
            }
            .reversed()
    }

    // =============================== Videos ===============================

    override suspend fun fetchVideos(episode: SEpisode): List<Video> {
        ensureLoggedIn()
        val detailUrl = itemUrl(episode.url).addQueryParameter("Fields", "MediaSources").build()
        val item = client.get(detailUrl).parseAs<ItemDto>(json)
        // Both streams play the default media source of the item
        val source = item.mediaSources?.firstOrNull()
        val subtitles = source?.let { subtitleTracks(item.id, it) }.orEmpty()
        val directUrl = streamUrl("$baseUrl/Videos/${item.id}/stream?static=True")
        // The server rejects a master playlist request without MediaSourceId
        val hlsUrl = streamUrl("$baseUrl/Videos/${item.id}/master.m3u8?MediaSourceId=${source?.id ?: item.id}&VideoCodec=h264&AudioCodec=aac&MaxStreamingBitrate=8000000")
        return listOf(
            Video(
                videoUrl = directUrl,
                videoTitle = "Direct Stream",
                headers = streamHeaders(directUrl),
                subtitleTracks = subtitles,
            ),
            Video(
                videoUrl = hlsUrl,
                videoTitle = "HLS (8Mbps)",
                headers = streamHeaders(hlsUrl),
                subtitleTracks = subtitles,
            ),
        )
    }

    // ============================== Filters ===============================

    override fun getFilterList() = AnimeFilterList(
        LibraryFilter(LIBRARIES),
        GenreFilter(),
        AgniSortFilter(),
        YearFilter(),
    )

    private class LibraryFilter(private val libraries: List<Pair<String, String>>) : AnimeFilter.Select<String>("Library", libraries.map { it.first }.toTypedArray()) {
        fun selectedId() = libraries[state].second
    }

    private class GenreFilter : AnimeFilter.Select<String>("Genre", GENRES.toTypedArray()) {
        fun selectedGenre() = if (state == 0) null else GENRES[state]
    }

    private class AgniSortFilter : AnimeFilter.Sort("Sort by", SORT_OPTIONS, Selection(0, true)) {
        fun sortValue() = SORT_VALUES[state?.index ?: 0]
        fun isAscending() = state?.ascending ?: true
    }

    private class YearFilter : AnimeFilter.Text("Year (e.g. 2024)")

    companion object {
        private val PATH_SEPARATOR_REGEX = Regex("[\\\\/]")
        private val HIDDEN_FOLDERS = setOf("tutorials", "song", "playlists")

        private const val EPISODE_FIELDS = "MediaSources,OriginalTitle,SortName,Overview,BackdropImageTags"

        private val LIBRARIES = listOf(
            "All Libraries" to "",
            "Bangla Movies" to "d6d7796e127b01138f8c2c4dc4b60f02",
            "Bollywood Movies" to "21f5d92db0a8d1a5d0f526c8d8bca689",
            "Hollywood Movies" to "cb65dd976efcaf208a83ba21856d1f67",
            "Animation Movies" to "36b7cb06a8877931044683388b8dcc1f",
            "Horror Movies" to "2ee7ab9a0e71901f8c71f54989f7ccdc",
            "Turkish Movies" to "7e8896a2a0224459ee27eca3755892a5",
            "Iranian Movies" to "e9b085bb5dc880331ea45e3b69fdbd02",
            "Korean & Hindi Movies" to "a11aa43a6f987ab76773430ae0dee4db",
            "Chinese Movies" to "b7e59048a8aaa09c96afc730dc18124a",
            "Web Series" to "2704a4f904f147fd945a4f5b25ffa320",
            "IMDB Top Movies" to "cf72f09a5e3ed3b3b412def312048962",
            "Tutorials" to "0c3958d909ab63aeb7021619ffa5cac1",
            "Collections" to "9d7ad6afe9afa2dab1a2f6e00ad28fa6",
            "Music Videos" to "92f75a1a41e354235f4aded775720801",
        )

        private val GENRES = listOf(
            "Any", "Action", "Adult", "Adventure", "Animation", "Biography",
            "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy",
            "History", "Horror", "Music", "Musical", "Mystery", "Reality-TV",
            "Romance", "Science Fiction", "Sci-Fi", "Short", "Sport",
            "Talk-Show", "Thriller", "TV Movie", "War", "Western",
        )

        private val SORT_OPTIONS = arrayOf("Name", "Date Added", "Rating", "Release Year", "Play Count")
        private val SORT_VALUES = arrayOf("SortName", "DateCreated,SortName", "CommunityRating,SortName", "ProductionYear,SortName", "PlayCount,SortName")
    }
}
