package eu.kanade.tachiyomi.animeextension.es.samatodenvideos

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Locale

internal const val VIDEOS_LABEL = "videos"
internal const val POST_PARAM = "post"
internal const val BUNNY_HOST = "iframe.mediadelivery.net"
internal const val CLOUDFLARE_HOST = ".cloudflarestream.com"

@Serializable
class FeedDto(private val feed: PostsDto) {
    val posts get() = feed.entry
}

@Serializable
class PostsDto(val entry: List<PostDto> = emptyList())

@Serializable
class PostResponseDto(val entry: PostDto)

@Serializable
class PostDto(
    private val title: TextDto,
    private val content: TextDto,
    private val published: TextDto,
    private val category: List<CategoryDto> = emptyList(),
    private val link: List<LinkDto>,
) {
    fun toSAnime() = SAnime.create().apply {
        val document = Jsoup.parse(content.text)
        val (credits, info) = document.parseInfo()
        url = "${linkTo("self")}?alt=json"
        title = this@PostDto.title.text
        thumbnail_url = document.selectFirst("img[src]")?.attr("src")
            ?: playerItems.firstNotNullOfOrNull { it.image }
        author = credits.joinToString().ifEmpty { null }
        artist = author
        description = info.joinToString("\n").ifEmpty { null }
        genre = category.map { it.term }.filter { it != VIDEOS_LABEL }.joinToString().ifEmpty { null }
        status = SAnime.COMPLETED
        initialized = true
    }

    /** The names of the authors, and the "label: value" lines about the video. */
    private fun Document.parseInfo(): Pair<List<String>, List<String>> {
        val (info, credits) = select("h3 + ul")
            .flatMap { list -> list.select("li").ifEmpty { listOf(list) } }
            .map { it.text().replaceFirst(CREDIT_PREFIX_REGEX, "") }
            .filter(String::isNotEmpty)
            .partition { ':' in it }
        return credits.distinct() to info
    }

    fun toSEpisodes(): List<SEpisode> {
        val items = playerItems
        val page = linkTo("alternate").toHttpUrl().encodedPath
        val id = linkTo("self").substringAfterLast("/")
        val date = synchronized(DATE_FORMAT) { DATE_FORMAT.tryParse(published.text) }
        return items.mapIndexed { index, item ->
            SEpisode.create().apply {
                url = "$page?$POST_PARAM=$id#$index"
                // The app removes the post's title from the names, so it can't be the whole name
                name = item.title?.takeUnless { it.isBlank() || it == title.text }
                    ?: if (items.size == 1) "Vídeo" else "Vídeo ${index + 1}"
                episode_number = index + 1f
                date_upload = date
            }
        }.reversed()
    }

    /** The videos of the post, which has a JW Player or an embedded one. */
    val playerItems: List<PlayerItemDto>
        get() {
            val setup = content.text.substringAfter(".setup(", "").split(SETUP_END_REGEX, limit = 2).first()
            if (setup.isEmpty()) {
                return Jsoup.parse(content.text, linkTo("alternate"))
                    .select("iframe[src*='//$BUNNY_HOST/'], iframe[src*='$CLOUDFLARE_HOST/']")
                    .map { PlayerItemDto(file = it.absUrl("src")) }
            }
            val player = try {
                setup.parseAs<PlayerItemDto>(PLAYER_JSON)
            } catch (_: SerializationException) {
                // Some posts are cut short
                val files = FILE_REGEX.findAll(setup).map { it.groupValues[2] }
                    .filterNot { file -> SUBTITLE_EXTENSIONS.any { file.endsWith(it) } }
                PlayerItemDto(playlist = files.map { PlayerItemDto(file = it) }.toList())
            }
            return player.playlist.ifEmpty { listOf(player) }.filter { it.playerSources.isNotEmpty() }
        }

    private fun linkTo(rel: String) = link.first { it.rel == rel }.href

    companion object {
        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT)
        private val CREDIT_PREFIX_REGEX = Regex("""^(?:edited by|artists?)\b[\s:]*""", RegexOption.IGNORE_CASE)
        private val SETUP_END_REGEX = Regex("""(?<=\})\s*\)""")
        private val FILE_REGEX = Regex("""\bfile["']?\s*:\s*(["'])(.+?)\1""")
        private val SUBTITLE_EXTENSIONS = listOf(".vtt", ".srt")

        @OptIn(ExperimentalSerializationApi::class)
        private val PLAYER_JSON = Json(jsonInstance) {
            isLenient = true
            allowTrailingComma = true
            allowComments = true
        }
    }
}

@Serializable
class TextDto(@SerialName("\$t") val text: String)

@Serializable
class CategoryDto(val term: String)

@Serializable
class LinkDto(val rel: String, val href: String)

/** A JW Player setup, or an item of its playlist. */
@Serializable
class PlayerItemDto(
    val title: String? = null,
    val image: String? = null,
    private val file: String? = null,
    private val sources: List<PlayerSourceDto> = emptyList(),
    private val tracks: List<PlayerTrackDto> = emptyList(),
    val playlist: List<PlayerItemDto> = emptyList(),
) {
    /** The versions of the video, one per language, with the site's default first. */
    val playerSources get() = sources.sortedByDescending { it.default }
        .ifEmpty { listOfNotNull(file).map { PlayerSourceDto(it) } }
        .filter { it.file.isNotBlank() }

    val subtitles get() = tracks.filter { it.kind == null || it.kind == "captions" || it.kind == "subtitles" }
}

@Serializable
class PlayerSourceDto(
    val file: String,
    val label: String? = null,
    val default: Boolean = false,
)

@Serializable
class PlayerTrackDto(
    val file: String,
    val label: String? = null,
    val kind: String? = null,
)

@Serializable
class LegacyEpisodeDto(
    private val videoUrl: String,
    val referer: String? = null,
) {
    fun toPlayerItem() = PlayerItemDto(file = videoUrl)
}
