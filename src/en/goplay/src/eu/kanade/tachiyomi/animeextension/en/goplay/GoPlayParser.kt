package eu.kanade.tachiyomi.animeextension.en.goplay

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal object GoPlayParser {

    private val EPISODE_NUMBER_REGEX = Regex("""(?:EP\.?\s*|Episode-)(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val TITLE_SUFFIX_REGEX = Regex("""\s*\(Episode\s+\d+(?:\.\d+)?\)\s*-\s*GoPlay$""", RegexOption.IGNORE_CASE)
    private val GENERIC_SUFFIX_REGEX = Regex("""\s*-\s*GoPlay$""", RegexOption.IGNORE_CASE)
    private val PUBLISHED_REGEX = Regex("""Published on\s+([A-Za-z]+\s+\d{1,2},\s+\d{4})""", RegexOption.IGNORE_CASE)

    private val DATE_FORMAT = ThreadLocal.withInitial {
        SimpleDateFormat("MMMM d, yyyy", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }

    fun isTurnstileChallenge(statusCode: Int, doc: Document): Boolean = statusCode == 404 && (
        doc.selectFirst(".cf-turnstile") != null ||
            doc.body().text().contains("Generating Access Token", ignoreCase = true)
        )

    fun parseListing(doc: Document): Pair<List<SAnime>, Boolean> {
        val seen = mutableSetOf<String>()
        val cards = doc.select("#indexepisodes")
            .ifEmpty { doc.select(".browse_entry") }
            .ifEmpty { doc.select(".indexsearchepisodes") }

        val items = cards.mapNotNull { card ->
            val link = card.selectFirst(
                "#indexepisodeimage a[href], .browse_entry_imagediv a[href]:not(.browse_bookmarkitem), a[href]:not(.browse_bookmarkitem)",
            ) ?: return@mapNotNull null
            val path = normalizePath(link.attr("href"))
            if (path.isBlank() || !seen.add(path)) return@mapNotNull null

            val title = card.selectFirst("#indexepisodetitle, .browse_entry_title, #indexsearchepisodetitle")
                ?.text()
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: return@mapNotNull null
            val img = card.selectFirst("#indexepisodeimage img, img.browse_entry_image, #searchepisodeimage img, img")
            val thumb = img?.attr("src")?.ifBlank { img.attr("data-src") }?.let(::normalizeUrl)

            SAnime.create().apply {
                url = path
                this.title = title
                thumbnail_url = thumb
            }
        }
        val hasNextPage = doc.selectFirst("a[rel=next], .pagination a.next, a[href*='page=']:has(i.fa-arrow-right)") != null
        return items to hasNextPage
    }

    fun parseDetails(doc: Document, fallbackUrl: String): SAnime {
        val rawTitle = doc.title()
            .replace(TITLE_SUFFIX_REGEX, "")
            .replace(GENERIC_SUFFIX_REGEX, "")
            .trim()
        val descriptionText = doc.selectFirst("#desctext")?.text()?.trim()
        val publishedText = doc.select("b")
            .firstOrNull { PUBLISHED_REGEX.containsMatchIn(it.text()) }
            ?.text()
            ?.let { PUBLISHED_REGEX.find(it)?.groupValues?.get(1) }
        val cast = doc.select(".artists_entry_main a[href*='/browse?artist=']")
            .mapNotNull { it.text().trim().takeIf(String::isNotEmpty) }
            .distinct()
        val cover = doc.selectFirst("meta[property='og:image']")?.attr("content")?.takeIf(String::isNotBlank)
            ?: doc.selectFirst("div#episodesodd img, div#episodeseven img")
                ?.let { it.attr("src").ifBlank { it.attr("data-src") } }
                ?.let(::normalizeUrl)

        return SAnime.create().apply {
            url = normalizePath(fallbackUrl)
            if (rawTitle.isNotEmpty()) title = rawTitle
            thumbnail_url = cover
            description = buildString {
                if (!descriptionText.isNullOrEmpty()) append(descriptionText)
                if (!publishedText.isNullOrEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append("Published: ").append(publishedText)
                }
                if (cast.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("Cast: ").append(cast.joinToString())
                }
            }.ifBlank { null }
            status = SAnime.UNKNOWN
        }
    }

    fun parseEpisodes(doc: Document, baseUrl: String): List<SEpisode> {
        val currentEpTitle = doc.selectFirst("#episodetitle")?.text()?.trim()
        val currentDate = doc.select("b")
            .firstOrNull { PUBLISHED_REGEX.containsMatchIn(it.text()) }
            ?.text()
            ?.let { PUBLISHED_REGEX.find(it)?.groupValues?.get(1) }
            ?.let(::parseDate)
            ?: 0L

        val richLinks = doc.select("div#episodesodd a[href*='Episode-'], div#episodeseven a[href*='Episode-']")
        val links = richLinks.ifEmpty { doc.select("li#episodeblock a[href*='Episode-']") }

        val seen = mutableSetOf<String>()
        return links.mapNotNull { link ->
            val path = normalizePath(link.attr("href"))
            if (path.isBlank() || !seen.add(path)) return@mapNotNull null

            val label = link.selectFirst("#episodesnumber")?.text()?.trim()
                ?: link.text().trim()
            val number = EPISODE_NUMBER_REGEX.find(label)?.groupValues?.get(1)?.toFloatOrNull()
                ?: EPISODE_NUMBER_REGEX.find(path)?.groupValues?.get(1)?.toFloatOrNull()
                ?: return@mapNotNull null
            val img = link.selectFirst("img")
            val thumb = img?.attr("src")?.ifBlank { img.attr("data-src") }?.let(::normalizeUrl)
            val isSelected = link.hasClass("blockselectedepisode") || link.selectFirst("img.selectedepisode") != null

            SEpisode.create().apply {
                url = path
                episode_number = number
                name = if (number % 1f == 0f) "Episode ${number.toInt()}" else "Episode $number"
                if (isSelected && currentDate > 0L) date_upload = currentDate
                if (!thumb.isNullOrBlank()) {
                    preview_url = if (thumb.startsWith("http")) thumb else "$baseUrl$thumb"
                }
                if (isSelected && !currentEpTitle.isNullOrBlank() && currentEpTitle != name) {
                    name = currentEpTitle
                }
            }
        }.sortedByDescending { it.episode_number }
    }

    fun parseDate(dateStr: String?): Long {
        if (dateStr.isNullOrBlank()) return 0L
        return runCatching { DATE_FORMAT.get()?.parse(dateStr.trim())?.time ?: 0L }.getOrDefault(0L)
    }

    fun normalizePath(href: String): String {
        val trimmed = href.trim()
        if (trimmed.isEmpty()) return ""
        val withoutScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            val idx = trimmed.indexOf('/', trimmed.indexOf("://") + 3)
            if (idx >= 0) trimmed.substring(idx) else "/"
        } else {
            trimmed
        }
        return if (withoutScheme.startsWith("/")) withoutScheme else "/$withoutScheme"
    }

    private fun normalizeUrl(raw: String): String? {
        val trimmed = raw.trim()
        return when {
            trimmed.isEmpty() -> null
            trimmed.startsWith("//") -> "https:$trimmed"
            else -> trimmed
        }
    }
}
