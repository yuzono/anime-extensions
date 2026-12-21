package eu.kanade.tachiyomi.animeextension.all.duckstreams

import eu.kanade.tachiyomi.animesource.model.SEpisode
import java.util.Locale

internal val ANIME_EPISODE_ID = Regex("^(?:kitsu|mal|anilist|anidb):\\d+:(\\d+)$")
internal val ANIME_ID_PREFIX = Regex("^(?:kitsu|mal|anilist|anidb):", RegexOption.IGNORE_CASE)

internal fun MetaDto?.isAnime(): Boolean = this?.genres?.any { it.equals("Anime", ignoreCase = true) } == true ||
    this?.videos.orEmpty().any { ANIME_EPISODE_ID.matches(it.id) }

internal fun MetaDto?.hasAbsoluteAnimeIds(): Boolean = this?.videos.orEmpty().any { ANIME_EPISODE_ID.matches(it.id) }

internal fun MetaDto?.regularEpisodeCount(): Int = this?.videos.orEmpty().count { (it.season ?: 1) > 0 && (it.episode ?: 0) > 0 }

internal fun MetaDto?.needsAnimeNumbering(media: MediaUrl): Boolean {
    if (this == null) return false
    if (ANIME_ID_PREFIX.containsMatchIn(media.baseId)) return false
    if (!isAnime() || hasAbsoluteAnimeIds()) return false
    val regular = videos.orEmpty().filter { (it.season ?: 0) > 0 }
    val seasons = regular.mapNotNull { it.season }.distinct()
    return regular.size > 26 || seasons.size > 1
}

internal fun episodeNumber(video: VideoDto, index: Int, isAnime: Boolean): Int? {
    if (isAnime) {
        val match = ANIME_EPISODE_ID.matchEntire(video.id)
        if (match != null) return match.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
        return video.episode?.takeIf { it > 0 }
    }
    return index + 1
}

/**
 * Separates the host-facing continuous episode number from a provider-verified series-absolute
 * episode number. [absolute] is populated per verified canonical video when [baseId] uses
 * series-absolute ids, even if unrelated videos carry foreign or blank ids; TVDB season/episode
 * coordinates and per-season entries never become absolute numbers by arithmetic.
 */
internal data class EpisodeNumbering(
    val display: Int?,
    val absolute: Int?,
)

private data class CanonicalAnimeId(
    val base: String,
    val episode: Int,
)

private fun String.parseCanonicalAnimeId(): CanonicalAnimeId? {
    val match = ANIME_EPISODE_ID.matchEntire(trim()) ?: return null
    val episode = match.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
    return CanonicalAnimeId(base = match.value.substringBeforeLast(':'), episode = episode)
}

private fun usesSeriesAbsoluteBase(
    videos: List<VideoDto>,
    isAnime: Boolean,
    baseId: String,
    perSeasonEntry: Boolean,
): Boolean {
    if (!isAnime || perSeasonEntry) return false
    val normalizedBase = baseId.trim()
    if (normalizedBase.isEmpty()) return false

    val regularParsed = videos.asSequence()
        .filter { (it.season ?: 1) > 0 }
        .map { it to it.id.parseCanonicalAnimeId() }
        .toList()
    val canonicalEntries = regularParsed.mapNotNull { (video, id) ->
        id?.takeIf { it.base.equals(normalizedBase, ignoreCase = true) }?.let { video to it }
    }
    if (canonicalEntries.isEmpty()) return false

    // Canonical baseId entries whose id suffix exceeds or overrides local season/episode
    // coordinates explicitly establish a series-absolute sequence regardless of stray foreign or
    // blank ids elsewhere in the list.
    val canonicalProvesAbsolute = canonicalEntries.any { (video, id) ->
        val localEp = video.episode?.takeIf { it > 0 }
        localEp != null && id.episode != localEp
    }
    if (canonicalProvesAbsolute) return true

    // Per-season Kitsu entries restart numbering at episode 1 per season. Reject series-absolute
    // promotion when baseId entries sit in season > 1 with restarted local numbering (e.g.
    // Ramparts of Ice S2 kitsu:50827:1..13) or another anime base covers another season cleanly.
    val laterCanonical = canonicalEntries.filter { (video, _) -> (video.season ?: 1) > 1 && video.episode != null }
    if (laterCanonical.isNotEmpty() && laterCanonical.all { (video, id) -> video.episode == id.episode }) {
        return false
    }

    val canonicalSeasons = canonicalEntries.map { (video, _) -> video.season ?: 1 }.toSet()
    val canonicalMax = canonicalEntries.maxOf { (_, id) -> id.episode }
    val baseProvider = normalizedBase.substringBefore(':')
    val hasOtherPerSeasonAnimeBase = canonicalMax <= canonicalEntries.size + 5 &&
        regularParsed.any { (video, id) ->
            if (id == null || id.base.equals(normalizedBase, ignoreCase = true)) return@any false
            if (!id.base.substringBefore(':').equals(baseProvider, ignoreCase = true)) return@any false
            val season = video.season ?: 1
            season !in canonicalSeasons && video.episode == id.episode
        }
    return !hasOtherPerSeasonAnimeBase
}

private fun repairCanonicalSeasonOneCoordinates(
    videos: List<VideoDto>,
    isAnime: Boolean,
    baseId: String,
    perSeasonEntry: Boolean,
): List<VideoDto> {
    if (!usesSeriesAbsoluteBase(videos, isAnime, baseId, perSeasonEntry)) return videos
    val normalizedBase = baseId.trim()
    return videos.map { video ->
        val season = video.season ?: 1
        if (season != 1) return@map video
        val canonical = video.id.parseCanonicalAnimeId() ?: return@map video
        if (!canonical.base.equals(normalizedBase, ignoreCase = true)) return@map video
        if (video.episode == canonical.episode) return@map video
        video.copy(season = 1, episode = canonical.episode)
    }
}

internal fun episodeNumberings(
    videos: List<VideoDto>,
    isAnime: Boolean,
    baseId: String,
    perSeasonEntry: Boolean = false,
): List<EpisodeNumbering> {
    if (!isAnime) {
        return videos.mapIndexed { index, video ->
            EpisodeNumbering(video.episode?.takeIf { it > 0 } ?: (index + 1), absolute = null)
        }
    }

    if (usesSeriesAbsoluteBase(videos, isAnime = true, baseId = baseId, perSeasonEntry = perSeasonEntry)) {
        val normalizedBase = baseId.trim()
        val canonicalIds = videos.map { video ->
            video.id.parseCanonicalAnimeId()?.takeIf { it.base.equals(normalizedBase, ignoreCase = true) }
        }
        val canonicalOffsetsBySeason = HashMap<Int, Int>()
        val maxCanonicalBySeason = HashMap<Int, Int>()
        videos.forEachIndexed { index, video ->
            val abs = canonicalIds[index]?.episode ?: return@forEachIndexed
            val season = video.season ?: 1
            maxCanonicalBySeason[season] = maxOf(maxCanonicalBySeason[season] ?: 0, abs)
            val localEp = video.episode?.takeIf { it > 0 } ?: return@forEachIndexed
            if (season == 1 && localEp != abs) return@forEachIndexed
            canonicalOffsetsBySeason[season] = maxOf(canonicalOffsetsBySeason[season] ?: Int.MIN_VALUE, abs - localEp)
        }

        val seasonOrder = videos.map { it.season ?: 1 }.distinct().sorted()
        val fallbackStartBySeason = HashMap<Int, Int>()
        var runningDisplayMax = 0
        for (season in seasonOrder) {
            fallbackStartBySeason[season] = runningDisplayMax
            val seasonCanonMax = maxCanonicalBySeason[season] ?: 0
            val seasonUncoveredCount = videos.indices.count { i ->
                (videos[i].season ?: 1) == season && canonicalIds[i] == null
            }
            runningDisplayMax = maxOf(runningDisplayMax, seasonCanonMax)
            if (season !in canonicalOffsetsBySeason && seasonUncoveredCount > 0) {
                runningDisplayMax += seasonUncoveredCount
            }
        }

        val nonCanonicalSeenInSeason = HashMap<Int, Int>()
        return videos.mapIndexed { index, video ->
            val abs = canonicalIds[index]?.episode
            if (abs != null) {
                return@mapIndexed EpisodeNumbering(abs, absolute = abs)
            }
            val season = video.season ?: 1
            val localEp = video.episode?.takeIf { it > 0 }
            val anchoredOffset = canonicalOffsetsBySeason[season]
            val display = when {
                anchoredOffset != null && localEp != null -> (anchoredOffset + localEp).takeIf { it > 0 }
                season == 1 && localEp != null -> localEp
                else -> {
                    val ordinal = (nonCanonicalSeenInSeason[season] ?: 0) + 1
                    nonCanonicalSeenInSeason[season] = ordinal
                    fallbackStartBySeason.getValue(season) + ordinal
                }
            }
            EpisodeNumbering(display, absolute = null)
        }
    }

    // Per-season metadata (TVDB, or separate Kitsu entries per season) restarts at episode 1.
    // Anime has no season selector in the host, so offset each season by the episodes before it
    // and show one continuous episode list. Playback URLs keep the original season/episode and do
    // not claim an absolute number unless the provider supplied series-absolute ids.
    val seasonMaxEpisode = HashMap<Int, Int>()
    for (video in videos) {
        val season = video.season ?: 1
        val idEpisode = video.id.parseCanonicalAnimeId()?.episode
        val localEpisode = video.episode?.takeIf { it > 0 } ?: idEpisode ?: continue
        seasonMaxEpisode[season] = maxOf(seasonMaxEpisode[season] ?: 0, localEpisode)
    }
    val seasonOffsets = HashMap<Int, Int>()
    var priorEpisodes = 0
    for (season in seasonMaxEpisode.keys.sorted()) {
        seasonOffsets[season] = priorEpisodes
        priorEpisodes += seasonMaxEpisode.getValue(season)
    }
    return videos.map { video ->
        val season = video.season ?: 1
        val idEpisode = video.id.parseCanonicalAnimeId()?.episode
        val localEpisode = video.episode?.takeIf { it > 0 } ?: idEpisode
        EpisodeNumbering(localEpisode?.let { seasonOffsets.getValue(season) + it }, absolute = null)
    }
}

internal fun episodeNumbers(
    videos: List<VideoDto>,
    isAnime: Boolean,
    baseId: String,
    perSeasonEntry: Boolean = false,
): List<Int?> = episodeNumberings(videos, isAnime, baseId, perSeasonEntry).map { it.display }

/** Extracts a season number from a per-season metadata title such as `Show Season 2`. */
internal fun metadataSeasonNumber(title: String?): Int? {
    val name = title?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
    val match = METADATA_SEASON_PATTERNS.firstNotNullOfOrNull { it.find(name) } ?: return null
    return match.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
}

/**
 * Metadata providers return separate single-season entries for some anime (for example Kitsu
 * `Show Season 2` with all videos labelled season 1, episodes 1..25). Treat them as that season
 * so `S02E01` releases and season-specific subtitles match.
 */
internal fun MetaDto?.singleSeasonNumber(): Int? {
    val videos = this?.videos.orEmpty()
    if (videos.isEmpty() || videos.any { (it.season ?: 1) > 1 }) return null
    return metadataSeasonNumber(this?.name)
}

/** Episode count before [beforeSeason], used to keep continuous anime episode numbers. */
internal fun priorSeasonEpisodeCount(meta: MetaDto?, beforeSeason: Int): Int {
    if (meta == null || beforeSeason <= 1) return 0
    val seasonMaxEpisode = HashMap<Int, Int>()
    for (video in meta.videos.orEmpty()) {
        val season = video.season ?: 1
        if (season < 1 || season >= beforeSeason) continue
        val idEpisode = ANIME_EPISODE_ID.matchEntire(video.id)
            ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        val episode = video.episode?.takeIf { it > 0 } ?: idEpisode ?: continue
        seasonMaxEpisode[season] = maxOf(seasonMaxEpisode[season] ?: 0, episode)
    }
    return seasonMaxEpisode.values.sum()
}

internal fun buildSeasonNumbers(
    meta: MetaDto?,
    includeSpecials: Boolean = false,
): List<Int> {
    val rawVideos = dropPlaceholderEpisodes(meta?.videos.orEmpty())
    if (rawVideos.isEmpty()) return emptyList()
    val singleSeason = meta.singleSeasonNumber()
    val seasons = rawVideos.asSequence()
        .map { video ->
            val sourceSeason = video.season ?: 1
            if (singleSeason != null && sourceSeason == 1) singleSeason else sourceSeason
        }
        .filter { it >= 0 && (includeSpecials || it != 0) }
        .distinct()
        .toList()
    val regular = seasons.filter { it > 0 }.sorted()
    val specials = if (0 in seasons) listOf(0) else emptyList()
    return regular + specials
}

internal fun buildEpisodeList(
    meta: MetaDto?,
    media: MediaUrl,
    includeSpecials: Boolean = false,
    episodeOffset: Int = 0,
    selectedSeason: Int? = null,
    groupBySeason: Boolean = false,
    anymexSeasonsHack: Boolean = false,
): List<SEpisode> {
    val rawVideos = meta?.videos.orEmpty()
    val isAnime = meta?.genres?.any { it.equals("Anime", ignoreCase = true) } == true ||
        rawVideos.any { ANIME_EPISODE_ID.matches(it.id) }
    val singleSeason = meta.singleSeasonNumber()
    val videos = if (isAnime) {
        rawVideos.mapNotNull { video ->
            val idEpisode = ANIME_EPISODE_ID.matchEntire(video.id)
                ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
            val sourceSeason = video.season ?: 1
            val season = if (singleSeason != null && sourceSeason == 1) singleSeason else sourceSeason
            val episode = video.episode?.takeIf { it > 0 } ?: idEpisode ?: return@mapNotNull null
            if (season < 0) return@mapNotNull null
            video.copy(season = season, episode = episode)
        }
    } else {
        rawVideos.map { video ->
            val sourceSeason = video.season ?: 1
            if (singleSeason != null && sourceSeason == 1) video.copy(season = singleSeason) else video
        }
    }
    val repaired = repairCanonicalSeasonOneCoordinates(videos, isAnime, media.baseId, perSeasonEntry = singleSeason != null)
    val merged = mergeEpisodeVideos(repaired)
    val regular = dropPlaceholderEpisodes(merged.filter { (it.season ?: 0) != 0 })
    val numberings = episodeNumberings(regular, isAnime, media.baseId, perSeasonEntry = singleSeason != null)
        .map { numbering ->
            val display = numbering.display?.let { if (episodeOffset > 0) it + episodeOffset else it }
            // An offset only changes the host-facing continuous number, never the verified
            // provider-absolute coordinate.
            EpisodeNumbering(display, numbering.absolute)
        }

    fun episodeTitle(video: VideoDto, fallback: String): String = sequenceOf(video.title, video.name)
        .filterNotNull()
        .map(String::trim)
        .firstOrNull(String::isNotEmpty)
        ?.replaceFirst(EPISODE_TITLE_PREFIX, "")
        ?.takeIf(String::isNotBlank)
        ?: fallback

    fun seasonLabel(season: Int): String = if (season == 0) "Specials" else "Season $season"

    fun buildEpisode(
        video: VideoDto,
        number: Int,
        displaySeason: Int,
        displayEpisode: Int,
        name: String,
        videoId: String,
        absoluteEpisode: Int? = null,
        scanlatorLabel: String? = null,
    ): SEpisode = SEpisode.create().apply {
        this.name = name
        this.scanlator = scanlatorLabel
        url = episodeMediaUrl(media, displaySeason, displayEpisode, videoId, absoluteEpisode)
        episode_number = number.toFloat()
        summary = video.overview ?: video.description
        preview_url = video.thumbnail
        date_upload = parseReleaseDateMillis(video.released) ?: 0L
    }

    val useSeasonLocalNumbers = selectedSeason != null || groupBySeason
    val regularEpisodes = regular.mapIndexedNotNull { index, video ->
        val numbering = numberings[index]
        val number = numbering.display ?: return@mapIndexedNotNull null
        val season = video.season ?: 0
        val providerEpisode = video.episode ?: 0
        // A verified series-absolute id is the canonical identity. In season 1 a conflicting
        // provider episode coordinate must not replace it (e.g. kitsu:12:901 labelled as S1E2).
        val episode = if (isAnime &&
            season == 1 &&
            numbering.absolute != null &&
            numbering.absolute > 0 &&
            providerEpisode != numbering.absolute
        ) {
            numbering.absolute
        } else {
            providerEpisode
        }
        val videoId = video.id.takeIf(String::isNotBlank)
            ?: if (isAnime) {
                numbering.absolute?.let { "${media.baseId}:$it" } ?: "${media.baseId}:$season:$episode"
            } else {
                "${media.baseId}:$season:$episode"
            }
        val displayNumber = if (useSeasonLocalNumbers) {
            episode.takeIf { it > 0 } ?: (index + 1)
        } else {
            number
        }
        val title = episodeTitle(video, "Episode $displayNumber")

        // Display formatting: when AnymeX seasons hack is enabled on flat grouped lists, prefix
        // titles with "S{season} E{ep} - " so AnymeXExtensionRuntimeBridge's regex detects seasons.
        val episodeName = when {
            anymexSeasonsHack && groupBySeason && selectedSeason == null -> "S$season E$displayNumber - $title"
            useSeasonLocalNumbers -> title
            isAnime && regular.size >= 60 -> if (title == "Episode $number") title else "Episode $number - $title"
            isAnime -> title
            else -> {
                val displayEpisode = episode.takeIf { it > 0 } ?: number
                "Season $season - Episode $displayEpisode - $title"
            }
        }
        val label = if (useSeasonLocalNumbers) seasonLabel(season) else null

        if (selectedSeason != null && season != selectedSeason) {
            null
        } else {
            buildEpisode(video, displayNumber, season, episode, episodeName, videoId, numbering.absolute, scanlatorLabel = label)
        }
    }

    if (selectedSeason != null && selectedSeason != 0) return regularEpisodes
    if (!includeSpecials && selectedSeason != 0) return regularEpisodes

    // Specials (season 0) are opt-in because metadata providers often include many OVAs/specials
    // that would interrupt the continuous anime numbering. When enabled, list them after regular
    // episodes with their own season-0 playback coordinates.
    val specials = dropPlaceholderEpisodes(merged.filter { (it.season ?: 0) == 0 })
    val nextNumber = if (useSeasonLocalNumbers) 1 else (regularEpisodes.maxOfOrNull { it.episode_number }?.toInt() ?: 0) + 1
    val specialEpisodes = specials.mapIndexed { index, video ->
        val season = 0
        val episode = video.episode?.takeIf { it > 0 } ?: (index + 1)
        val number = nextNumber + index
        val videoId = video.id.takeIf(String::isNotBlank) ?: "${media.baseId}:$season:$episode"
        val title = episodeTitle(video, "Special $episode")
        val specialName = when {
            anymexSeasonsHack && groupBySeason && selectedSeason == null -> "S0 E$episode - $title"
            isAnime || useSeasonLocalNumbers -> {
                if (title == "Special $episode" || title.startsWith("Special ", ignoreCase = true)) {
                    title
                } else {
                    "Special $episode - $title"
                }
            }
            else -> "Season 0 - Episode $episode - $title"
        }
        val label = if (useSeasonLocalNumbers) seasonLabel(0) else null
        buildEpisode(video, number, season, episode, specialName, videoId, absoluteEpisode = null, scanlatorLabel = label)
    }
    return if (selectedSeason == 0) specialEpisodes else regularEpisodes + specialEpisodes
}

internal data class ExpectedEpisode(
    val absolute: Int?,
    val season: Int?,
    val episode: Int?,
    val acceptsSeasonOneAlias: Boolean = false,
)

@Suppress("UNUSED_PARAMETER")
internal fun expectedEpisode(media: MediaUrl, episodeNumber: Float? = null): ExpectedEpisode {
    val explicitAbsolute = media.absoluteEpisode?.takeIf { it > 0 }
    // Old library URLs predate the explicit `a:` coordinate. Recover an absolute id only when the
    // provider video id suffix clearly differs from the local episode (for example
    // kitsu:12:1025 on S21E134). Per-season entries such as kitsu:12268:1 are left local, and the
    // host's display number is never promoted to a verified absolute episode hint.
    val legacyMatch = media.videoId?.let(ANIME_EPISODE_ID::matchEntire)
    val legacyIdNumber = legacyMatch?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
    val legacyAbsolute = legacyIdNumber?.takeIf { media.episode == null || it != media.episode }
    val absolute = explicitAbsolute ?: legacyAbsolute
    // Keep provider season/episode coordinates for multi-season mappings such as S21E134
    // (kitsu:12:1025), but a conflicting season-1 coordinate cannot overwrite the canonical
    // series-absolute episode. This also repairs legacy URLs saved as e:1:2|v:kitsu:12:901.
    val providerEpisode = media.episode?.takeIf { episode ->
        absolute == null || media.season != 1 || episode == absolute
    }
    // Separate per-season Kitsu entries (e.g. kitsu:50827:1 for Ramparts of Ice Season 2) are
    // displayed as season > 1 but indexed by the provider under local season 1 (ep 1..N). Allow
    // matching both displayed season labels (S02E01) and provider-local labels (S01E01, Ep 01, - 01)
    // without fabricating an absolute episode number.
    val acceptsSeasonOneAlias = absolute == null &&
        media.season != null &&
        media.season > 1 &&
        media.episode != null &&
        legacyIdNumber == media.episode
    return ExpectedEpisode(
        absolute = absolute,
        season = media.season,
        episode = providerEpisode ?: absolute,
        acceptsSeasonOneAlias = acceptsSeasonOneAlias,
    )
}

private val METADATA_SEASON_PATTERNS = listOf(
    Regex("(?i)\\bseason\\s*0*(\\d{1,2})\\b"),
    Regex("(?i)\\b0*(\\d{1,2})(?:st|nd|rd|th)\\s+season\\b"),
)
private val HASH_OR_DIGITS = Regex("(?i)^(?:[0-9a-f]{8}|\\d+)$")
private const val EPISODE_NUMBER_BOUNDARY = "(?!\\.\\d{1,2}(?:ch)?(?![a-z0-9]))(?!-\\s*(?:bit|ch)\\b)(?=\\z|[^\\w]|v\\d)"
private val SXXEYY = Regex(
    "(?i)(?<![a-z0-9])S0*(\\d{1,2})[\\s._-]*E0*(\\d{1,4})$EPISODE_NUMBER_BOUNDARY",
)
private val X_STYLE = Regex(
    "(?i)(?<![a-z0-9])0*(\\d{1,2})\\s*x\\s*0*(\\d{1,4})$EPISODE_NUMBER_BOUNDARY",
)
private val SEASON_EPISODE_WORDS = Regex(
    "(?i)\\bseason\\s*0*(\\d{1,2})[\\s,._/-]*(?:episode|ep\\.?|e)\\s*0*(\\d{1,4})$EPISODE_NUMBER_BOUNDARY",
)
private val SEASON_SEPARATED_EPISODE = Regex(
    "(?i)(?<![a-z0-9])S0*(\\d{1,2})[\\s._-]+0*(\\d{1,3})$EPISODE_NUMBER_BOUNDARY",
)
private val SEASON_MARKER = Regex("(?i)(?<![a-z0-9])S0*(\\d{1,2})(?![a-z0-9])")
private val ORDINAL_SEASON_MARKER = Regex("(?i)\\b0*(\\d{1,2})(?:st|nd|rd|th)\\s+season\\b")
private val SEASON_WORD_MARKER = Regex("(?i)\\bseason\\s*0*(\\d{1,2})(?![a-z0-9])")
private val NUMBERED_EPISODE_NUMBER = Regex(
    "(?i)(?<![a-z0-9])(?:e|ep|episode)[\\s._-]*0*(\\d{1,4})$EPISODE_NUMBER_BOUNDARY",
)
private val DASH_EPISODE_NUMBER = Regex(
    "(?i)(?<![\\w.])\\s*-\\s*-?(?!0*(?:19|20)\\d{2}$EPISODE_NUMBER_BOUNDARY)0*(\\d{1,4})$EPISODE_NUMBER_BOUNDARY",
)
private val NUMBERED_EPISODE_LABEL = Regex(
    "(?i)(?<![a-z0-9])(?:e|ep|episode)[\\s._-]*0*\\d+$EPISODE_NUMBER_BOUNDARY",
)
private val DASH_EPISODE_LABEL = Regex(
    "(?i)(?<![\\w.])\\s*-\\s*(?!0*(?:19|20)\\d{2}$EPISODE_NUMBER_BOUNDARY)0*\\d{1,4}$EPISODE_NUMBER_BOUNDARY",
)
private val EXPLICIT_DISPLAY_EPISODE_MARKERS = listOf(
    SXXEYY,
    X_STYLE,
    SEASON_EPISODE_WORDS,
    SEASON_SEPARATED_EPISODE,
    NUMBERED_EPISODE_LABEL,
)
private val RELEASE_METADATA_DATE = Regex("\\b(?:19|20)\\d{2}-\\d{2}-\\d{2}\\b")
private val STANDALONE_RELEASE_YEAR = Regex("\\b(?:19|20)\\d{2}\\b")
private val EXPLICIT_EPISODE_WORD_BEFORE_YEAR = Regex("(?i)(?:^|[^a-z0-9])(?:ep\\.?|episode)[\\s._-]*$")
private val DECIMAL_AUDIO_RANGE = Regex("\\b\\d+\\.\\d+\\s*[-~]\\s*\\d+\\.\\d+\\b")

/** Pure name check. [season] may be null (absolute numbering). */
internal fun filenameMatchesEpisode(name: String, season: Int?, episode: Int): Boolean {
    val expected = if (season == null) {
        ExpectedEpisode(episode, null, episode)
    } else {
        ExpectedEpisode(null, season, episode)
    }
    return filenameMatchesEpisode(name, expected)
}

/** True when a stream represents a multi-file pack / season pack. */
internal fun StreamDto.looksLikePack(): Boolean {
    val data = streamData
    if (data?.parsedFile?.seasonPack == true) return true
    if (data?.filename?.sanitizeEpisodeText()?.looksLikePackLabel() == true) return true
    if (data?.folderName?.sanitizeEpisodeText()?.looksLikePackLabel() == true) return true
    if (data?.torrent?.title?.sanitizeEpisodeText()?.looksLikePackLabel() == true) return true
    return behaviorHints?.filename?.sanitizeEpisodeText()?.looksLikePackLabel() == true
}

internal enum class EpisodeMatchStatus {
    /** Metadata filename/selection explicitly confirms the requested episode. */
    MATCH,

    /** A filename or selected file explicitly names a different episode. Never playable. */
    MISMATCH,

    /** No usable episode label (or an unsplit pack). Only usable with explicit opt-in. */
    UNCONFIRMED,
}

internal fun StreamDto.episodeMatchStatus(expected: ExpectedEpisode): EpisodeMatchStatus {
    val isTorrent = infoHash != null || streamData?.torrent != null
    val selected = selectedFileNames()
    if (selected.any { it.sanitizeEpisodeText().looksLikePackLabel() }) {
        return EpisodeMatchStatus.UNCONFIRMED
    }
    val labelledSelected = selected.filter { it.hasEpisodeLabel() }
    // AIOStreams marks a file inside a season-pack release as seasonPack=true because the folder
    // name carries the season. When the stream selects one file (fileIdx or a direct HTTP URL),
    // its explicit episode label is authoritative over container pack metadata.
    val hasSelectedSingleFile = hasSelectedFileIndex() || hasPlayableHttpUrl() || !looksLikePack()

    if (labelledSelected.isNotEmpty() && hasSelectedSingleFile) {
        if (!labelledSelected.all { filenameMatchesEpisode(it, expected) }) {
            return EpisodeMatchStatus.MISMATCH
        }
        if (!isTorrent && hasExplicitDisplayEpisodeConflict(expected)) {
            return EpisodeMatchStatus.MISMATCH
        }
        return EpisodeMatchStatus.MATCH
    }

    if (looksLikePack()) {
        return EpisodeMatchStatus.UNCONFIRMED
    }

    val names = fallbackEpisodeNames()
    // No release name means no episode was identified, whether the stream is HTTP or torrent.
    // Playback selection requires an explicit MATCH; unlabelled streams are never silently trusted.
    if (names.isEmpty()) return EpisodeMatchStatus.UNCONFIRMED
    if (names.any { it.sanitizeEpisodeText().looksLikePackLabel() }) {
        return EpisodeMatchStatus.UNCONFIRMED
    }
    val labelledNames = names.filter { it.hasEpisodeLabel() }
    if (labelledNames.isNotEmpty()) {
        return if (labelledNames.all { filenameMatchesEpisode(it, expected) }) {
            EpisodeMatchStatus.MATCH
        } else {
            EpisodeMatchStatus.MISMATCH
        }
    }
    return if (names.any { filenameMatchesEpisode(it, expected) }) {
        EpisodeMatchStatus.MATCH
    } else {
        EpisodeMatchStatus.UNCONFIRMED
    }
}

internal fun StreamDto.matchesExpectedEpisode(expected: ExpectedEpisode): Boolean = episodeMatchStatus(expected) == EpisodeMatchStatus.MATCH

/** True only when a filename/selection explicitly names another episode. */
internal fun StreamDto.explicitlyMismatchesEpisode(expected: ExpectedEpisode): Boolean = episodeMatchStatus(expected) == EpisodeMatchStatus.MISMATCH

/**
 * Legacy prefilter that still admits unlabelled HTTP results. Playback uses
 * [matchesExpectedEpisode]; this helper is kept only for callers that explicitly want to
 * inspect explicit mismatches separately from unconfirmed names.
 */
internal fun StreamDto.matchesExpectedEpisodeOrUnlabelled(expected: ExpectedEpisode): Boolean = episodeMatchStatus(expected) != EpisodeMatchStatus.MISMATCH

/**
 * Accepts HTTP streams when they are movies, explicitly match [expected], or are unlabelled
 * non-pack HTTP streams (16.17 fallback). Explicit mismatches and unsplit season packs remain
 * rejected.
 */
internal fun StreamDto.acceptsAsHttpEpisode(expected: ExpectedEpisode, isMovie: Boolean): Boolean {
    if (isMovie) return true
    return when (episodeMatchStatus(expected)) {
        EpisodeMatchStatus.MATCH -> true
        EpisodeMatchStatus.MISMATCH -> false
        EpisodeMatchStatus.UNCONFIRMED -> !hasUnverifiedPackLabel()
    }
}

private fun StreamDto.hasUnverifiedPackLabel(): Boolean {
    if (looksLikePack()) return true
    return fallbackEpisodeNames().any { it.sanitizeEpisodeText().looksLikePackLabel() }
}

private fun StreamDto.selectedFileNames(): List<String> = listOfNotNull(
    behaviorHints?.filename,
    streamData?.filename,
).map { it.trim() }
    .filter { it.isNotEmpty() }
    .distinct()

private fun StreamDto.hasSelectedFileIndex(): Boolean = (streamData?.torrent?.fileIdx ?: fileIdx)?.let { it >= 0 } == true

private fun StreamDto.hasPlayableHttpUrl(): Boolean {
    val value = url?.trim().orEmpty()
    return value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)
}

private fun StreamDto.fallbackEpisodeNames(): List<String> = listOfNotNull(
    name,
    title,
    description,
    streamData?.torrent?.title,
    streamData?.folderName,
).map(String::trim)
    .filter(String::isNotEmpty)
    .distinct()

private fun StreamDto.hasExplicitDisplayEpisodeConflict(expected: ExpectedEpisode): Boolean {
    val displays = listOfNotNull(name, title, description)
        .map(String::trim)
        .filter(String::isNotEmpty)
    for (display in displays) {
        val clean = display.sanitizeEpisodeText()
        if (clean.looksLikePackLabel()) continue
        if (!clean.hasExplicitEpisodeMarker()) continue
        if (filenameMatchesEpisode(clean, expected)) continue
        val numbers = episodeNumbersIn(clean)
        val hasAnySeason = SXXEYY.containsMatchIn(clean) ||
            X_STYLE.containsMatchIn(clean) ||
            SEASON_EPISODE_WORDS.containsMatchIn(clean) ||
            SEASON_SEPARATED_EPISODE.containsMatchIn(clean) ||
            SEASON_MARKER.containsMatchIn(clean) ||
            SEASON_WORD_MARKER.containsMatchIn(clean) ||
            ORDINAL_SEASON_MARKER.containsMatchIn(clean)
        if (!hasAnySeason && expected.episode != null && expected.episode in numbers && expected.absolute == null) {
            continue
        }
        return true
    }
    return false
}

private fun String.sanitizeEpisodeText(): String {
    val withoutDates = withoutReleaseYearRanges()
        .replace(RELEASE_METADATA_DATE, " ")
        .replace(DECIMAL_AUDIO_RANGE, " ")
    return STANDALONE_RELEASE_YEAR.replace(withoutDates) { match ->
        val prefix = withoutDates.substring(0, match.range.first)
        if (EXPLICIT_EPISODE_WORD_BEFORE_YEAR.containsMatchIn(prefix)) match.value else " "
    }
}

private fun String.hasExplicitEpisodeMarker(): Boolean {
    val label = sanitizeEpisodeText()
    return EXPLICIT_DISPLAY_EPISODE_MARKERS.any { it.containsMatchIn(label) }
}

private fun String.hasEpisodeLabel(): Boolean {
    val label = sanitizeEpisodeText()
    return SXXEYY.containsMatchIn(label) ||
        X_STYLE.containsMatchIn(label) ||
        SEASON_EPISODE_WORDS.containsMatchIn(label) ||
        SEASON_SEPARATED_EPISODE.containsMatchIn(label) ||
        NUMBERED_EPISODE_LABEL.containsMatchIn(label) ||
        DASH_EPISODE_LABEL.containsMatchIn(label)
}

private fun matchesExpectedSeason(season: Int?, expected: ExpectedEpisode): Boolean = season == expected.season || (expected.acceptsSeasonOneAlias && season == 1)

private fun matchesSeasonEpisodePair(season: Int?, episode: Int?, expected: ExpectedEpisode): Boolean {
    if (matchesExpectedSeason(season, expected) && episode == expected.episode) return true
    return expected.absolute != null && season == 1 && episode == expected.absolute
}

internal fun filenameMatchesEpisode(name: String, expected: ExpectedEpisode): Boolean {
    val label = name.sanitizeEpisodeText()
    if (label.looksLikePackLabel()) return false

    val seasonEpisodes = SXXEYY.findAll(label).toList()
    if (seasonEpisodes.isNotEmpty()) {
        return seasonEpisodes.any { match ->
            matchesSeasonEpisodePair(
                match.groupValues[1].toIntOrNull(),
                match.groupValues[2].toIntOrNull(),
                expected,
            )
        }
    }

    val xEpisodes = X_STYLE.findAll(label).toList()
    if (xEpisodes.isNotEmpty()) {
        return xEpisodes.any { match ->
            matchesExpectedSeason(match.groupValues[1].toIntOrNull(), expected) &&
                match.groupValues[2].toIntOrNull() == expected.episode
        }
    }

    val wordEpisodes = SEASON_EPISODE_WORDS.findAll(label).toList()
    if (wordEpisodes.isNotEmpty()) {
        return wordEpisodes.any { match ->
            matchesExpectedSeason(match.groupValues[1].toIntOrNull(), expected) &&
                match.groupValues[2].toIntOrNull() == expected.episode
        }
    }

    val separatedEpisodes = SEASON_SEPARATED_EPISODE.findAll(label).toList()
    if (separatedEpisodes.isNotEmpty()) {
        return separatedEpisodes.any { match ->
            matchesExpectedSeason(match.groupValues[1].toIntOrNull(), expected) &&
                match.groupValues[2].toIntOrNull() == expected.episode
        }
    }

    val seasonMarkers = buildSet {
        SEASON_MARKER.findAll(label).forEach { match ->
            match.groupValues[1].toIntOrNull()?.let(::add)
        }
        SEASON_WORD_MARKER.findAll(label).forEach { match ->
            match.groupValues[1].toIntOrNull()?.let(::add)
        }
        ORDINAL_SEASON_MARKER.findAll(label).forEach { match ->
            match.groupValues[1].toIntOrNull()?.let(::add)
        }
    }
    val numbers = episodeNumbersIn(label)
    // A provider-verified series-absolute number wins over loose "Season N" folder hints. Explicit
    // SxxEyy markers above remain authoritative.
    if (expected.absolute != null && expected.absolute in numbers) return true
    if (seasonMarkers.isNotEmpty()) {
        if (expected.season != null && seasonMarkers.none { matchesExpectedSeason(it, expected) }) return false
        return expected.episode?.let { it in numbers } == true
    }
    if (expected.season != null && expected.season > 1 && !expected.acceptsSeasonOneAlias) return false
    return expected.episode?.let { it in numbers } == true
}

private fun episodeNumbersIn(name: String): Set<Int> = buildSet {
    NUMBERED_EPISODE_NUMBER.findAll(name).forEach { match ->
        match.groupValues[1].toIntOrNull()?.let(::add)
    }
    DASH_EPISODE_NUMBER.findAll(name).forEach { match ->
        match.groupValues[1].toIntOrNull()?.let(::add)
    }
}

internal fun streamReleaseGroup(stream: StreamDto): String? {
    val filename = stream.behaviorHints?.filename
    if (filename != null) {
        BRACKET_GROUP.findAll(filename).forEach { match ->
            val group = match.groupValues[1].trim()
            if (group.isEmpty() || group.lowercase(Locale.US) in GROUP_TAGS) return@forEach
            if (group.length > 30 || HASH_OR_DIGITS.matches(group)) return@forEach
            return group
        }
    }
    return stream.streamData?.parsedFile?.releaseGroup?.trim()?.takeIf(String::isNotEmpty)
}

internal fun streamIndexer(stream: StreamDto): String? {
    val marker = INDEXER_MARKER.find(stream.title.orEmpty())
        ?: INDEXER_MARKER.find(stream.description.orEmpty())
    return marker?.groupValues?.get(1)?.trim()?.takeIf(String::isNotEmpty)
        ?: stream.streamData?.indexer?.trim()?.takeIf(String::isNotEmpty)
}

enum class StreamTitleStyle {
    MINIMAL,
    EMOJI,
}

internal fun formatStreamVideoTitle(
    releaseGroup: String?,
    indexer: String?,
    resolution: String?,
    bitrate: String?,
    size: String?,
    format: String?,
    language: String?,
    isTorrent: Boolean = false,
    style: StreamTitleStyle = StreamTitleStyle.MINIMAL,
): String {
    val seen = mutableSetOf<String>()
    fun raw(value: String?): String? {
        val text = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return text.takeIf { seen.add(it.lowercase(Locale.US)) }
    }

    val sourceType = if (isTorrent) "Torrent" else "HTTP"
    val hasDetails = listOf(releaseGroup, indexer, resolution, bitrate, size, format, language)
        .any { !it.isNullOrBlank() }
    // Bitrate is derived from size and duration, so only show it when size is missing.
    val detailBitrate = bitrate.takeIf { size.isNullOrBlank() }

    // Two scannable lines: what it is first, then technical details and origin.
    return when (style) {
        StreamTitleStyle.MINIMAL -> {
            // Quiet, monochrome, iOS-like: text glyphs instead of colour emoji, light separators.
            fun part(symbol: String, value: String?): String? = raw(value)?.let { "$symbol $it" }
            val primary = listOfNotNull(
                part("◈", resolution),
                part("▤", size),
                part("◎", language),
                if (hasDetails) part(if (isTorrent) "⇅" else "↗", sourceType) else null,
            )
            val secondary = listOfNotNull(
                part("»", detailBitrate),
                part("▭", format),
                part("▪", releaseGroup),
                part("◉", indexer),
            )
            listOf(primary, secondary)
                .map { it.joinToString("  ·  ") }
                .filter(String::isNotEmpty)
                .joinToString("\n")
                .ifBlank { "Video" }
        }
        StreamTitleStyle.EMOJI -> {
            fun part(icon: String, value: String?): String? = raw(value)?.let { "$icon $it" }
            val primary = listOfNotNull(
                part("🎬", resolution),
                part("📦", size),
                part("🗣️", language),
                if (hasDetails) part(if (isTorrent) "🧲" else "🌐", sourceType) else null,
            )
            val secondary = listOfNotNull(
                part("⚡", detailBitrate),
                part("🎞️", format),
                part("🏷️", releaseGroup),
                part("📡", indexer),
            )
            listOf(primary, secondary)
                .map { it.joinToString("  •  ") }
                .filter(String::isNotEmpty)
                .joinToString("\n")
                .ifBlank { "🎬 Video" }
        }
    }
}

private val PLACEHOLDER_EPISODE_TITLE = Regex("(?i)^(?:episode|ep\\.?)\\s*\\d+$")

private fun VideoDto.isPlaceholderEpisode(): Boolean {
    val episodeTitle = sequenceOf(title, name)
        .mapNotNull { it?.trim() }
        .firstOrNull(String::isNotEmpty)
    val genericTitle = episodeTitle == null || PLACEHOLDER_EPISODE_TITLE.matches(episodeTitle)
    return available == false &&
        released.isNullOrBlank() &&
        overview.isNullOrBlank() &&
        description.isNullOrBlank() &&
        genericTitle
}

/**
 * Metadata providers sometimes list an announced next season (or unaired episodes) as unavailable
 * placeholder entries ("Episode 1", no air date, no overview). Drop those while keeping real
 * episodes. If everything is a placeholder, keep the list so the series still opens.
 */
internal fun dropPlaceholderEpisodes(videos: List<VideoDto>): List<VideoDto> {
    if (videos.isEmpty()) return videos
    val filtered = videos.filterNot(VideoDto::isPlaceholderEpisode)
    return filtered.ifEmpty { videos }
}

internal fun mergeEpisodeVideos(vararg groups: List<VideoDto>): List<VideoDto> {
    val episodesByCoord = LinkedHashMap<Pair<Int, Int>, MutableList<VideoDto>>()
    for (video in groups.asSequence().flatten()) {
        val season = video.season?.takeIf { it >= 0 } ?: continue
        val episode = video.episode?.takeIf { it > 0 } ?: continue
        val key = season to episode
        val bucket = episodesByCoord.getOrPut(key) { mutableListOf() }
        val canonicalKey = canonicalVideoIdentity(video)

        if (bucket.isEmpty()) {
            bucket += video
            continue
        }

        val matchingIndex = if (canonicalKey != null) {
            bucket.indexOfFirst { canonicalVideoIdentity(it) == canonicalKey }
        } else {
            0
        }
        if (matchingIndex >= 0) {
            val current = bucket[matchingIndex]
            bucket[matchingIndex] = selectMoreCompleteVideo(current, video)
        } else {
            val fallbackIndex = bucket.indexOfFirst { canonicalVideoIdentity(it) == null }
            if (fallbackIndex >= 0) {
                bucket[fallbackIndex] = selectMoreCompleteVideo(bucket[fallbackIndex], video)
            } else {
                // Both entries carry distinct verified canonical anime ids on the same (season,
                // episode) coordinate, so keep both rather than letting one overwrite the other.
                bucket += video
            }
        }
    }
    return episodesByCoord.values
        .flatten()
        .sortedWith(
            compareBy(
                { it.season ?: 0 },
                { it.episode ?: 0 },
                { it.id.parseCanonicalAnimeId()?.episode ?: Int.MAX_VALUE },
            ),
        )
}

private fun canonicalVideoIdentity(video: VideoDto): String? = video.id.parseCanonicalAnimeId()?.let { "${it.base.lowercase(Locale.ROOT)}:${it.episode}" }

private fun selectMoreCompleteVideo(current: VideoDto, candidate: VideoDto): VideoDto {
    val winner = if (candidate.completenessScore() > current.completenessScore()) candidate else current
    val loser = if (winner === candidate) current else candidate
    val canonicalWinnerId = canonicalVideoIdentity(winner)
    val canonicalLoserId = canonicalVideoIdentity(loser)
    return if (canonicalWinnerId == null && canonicalLoserId != null) {
        winner.copy(id = loser.id)
    } else {
        winner
    }
}

private fun VideoDto.completenessScore(): Int = listOf(
    title,
    name,
    overview,
    description,
    thumbnail,
    released,
    id,
).count { !it.isNullOrBlank() }

private val EPISODE_TITLE_PREFIX = Regex(
    "^(?:S\\d+[\\s:_.-]*E\\d+|Season\\s+\\d+[\\s,:-]+(?:Episode|Ep\\.?)\\s*\\d+|Episode\\s+\\d+|Ep\\.?\\s*\\d+)\\s*[-–—:]?\\s*",
    RegexOption.IGNORE_CASE,
)
private val BRACKET_GROUP = Regex("\\[([^]]+)]")
private val INDEXER_MARKER = Regex("(?:⚙️|🔍|📡|🏷️)\\s*([^\\n]+)")
private val GROUP_TAGS = setOf(
    "1080p", "2160p", "720p", "480p", "4320p", "1440p", "4k", "uhd", "hevc", "x265", "h265", "aac",
    "batch", "dual", "multi", "bd", "web-dl", "webdl", "web", "x264", "h264", "av1", "10bit", "8bit",
)
