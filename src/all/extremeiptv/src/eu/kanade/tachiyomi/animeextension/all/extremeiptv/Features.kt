package eu.kanade.tachiyomi.animeextension.all.extremeiptv

import java.security.MessageDigest
import java.text.Normalizer
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Pure, JVM-testable logic for v16.5 features. No Android/org.json here. */

object TitleNormalizer {
    // Only unambiguous quality/format/language-format tags. Generic words like
    // "english", "multi", "web", "complete" are real title words on real
    // providers ("The English Game" must not normalize to "the game").
    private val tags =
        setOf(
            "4k",
            "uhd",
            "fhd",
            "hd",
            "sd",
            "hdr",
            "hdr10",
            "dolby",
            "vision",
            "atmos",
            "hevc",
            "x265",
            "x264",
            "h265",
            "h264",
            "multisub",
            "vostfr",
            "vf",
            "vost",
            "truefrench",
            "dubbed",
            "dub",
            "subbed",
            "bluray",
            "webrip",
            "webdl",
            "hdrip",
            "dvdrip",
            "cam",
            "remux",
            "proper",
            "repack",
            "uncut",
            "imax",
            "10bit",
            "aac",
            "ac3",
            "dts",
            "multiaudio",
            "1080p",
            "720p",
            "480p",
            "2160p",
            "360p",
            "3d",
            "مترجم",
            "مدبلج",
            "مترجمة",
            "مدبلجة",
        )
    private val yearRegex = Regex("""\b(19\d{2}|20\d{2})\b""")

    fun extractYear(title: String): String? = yearRegex.findAll(title).lastOrNull()?.value

    /** Display title: strip bracketed tags and trailing quality/language tokens, keep year. */
    fun cleanDisplay(title: String): String {
        var t =
            title.replace(Regex("""[\[({][^\])}]*[\])}]""")) { m ->
                // Keep a bracketed year and meaningful bracket text; drop tag brackets.
                val inner =
                    m.value
                        .drop(1)
                        .dropLast(1)
                        .trim()
                if (yearRegex.matches(inner)) {
                    m.value
                } else if (inner.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).all { it.isBlank() || it in tags }) {
                    " "
                } else {
                    " $inner "
                }
            }
        t =
            t.replace(
                Regex("""\s*[-|•·]\s*(4K|UHD|FHD|HD|SD|MULTISUB|VOSTFR|VF|VO|HDR|HEVC|x265)(?![\p{L}\p{N}]).*$""", RegexOption.IGNORE_CASE),
                "",
            )
        t = t.replace(Regex("""\s+"""), " ").trim(' ', '-', '|', '•', '·', ':')
        return t.ifBlank { title.trim() }
    }

    /**
     * Normalized grouping/search key. Unicode-aware: Arabic/CJK/etc. titles
     * keep their letters (the old [^a-z0-9] strip emptied ~12k Arabic titles
     * on a real provider, breaking their grouping and search entirely).
     * Arabic letter variants are folded (إ/أ/آ→ا, ة→ه, ى→ي, tatweel dropped).
     * Bracketed text is only dropped when it is purely tags/year — bracketed
     * distinguishing text ("مرايا 99") stays. Never returns blank for a
     * non-blank title (numeric titles like "1992" keep their token).
     */
    fun normalize(title: String): String {
        var t =
            Normalizer
                .normalize(title.lowercase(), Normalizer.Form.NFD)
                .replace(Regex("""\p{Mn}+"""), "")
                .replace('إ', 'ا')
                .replace('أ', 'ا')
                .replace('آ', 'ا')
                .replace('ة', 'ه')
                .replace('ى', 'ي')
                .replace('ـ', ' ')
        t =
            t.replace(Regex("""[\[({]([^\])}]*)[\])}]""")) { m ->
                val inner = m.groupValues[1]
                val words = inner.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() }
                if (words.all { it in tags || yearRegex.matches(it) }) " " else " $inner "
            }
        t = t.replace(Regex("""[^\p{L}\p{N}]+"""), " ")
        val all = t.split(' ').filter { it.isNotBlank() }
        val words = all.filterNot { it in tags }.filterNot { yearRegex.matches(it) }
        return (words.ifEmpty { all }).joinToString(" ").trim()
    }

    fun groupKey(
        title: String,
        isSeries: Boolean,
        releaseYear: String? = null,
    ): String = (if (isSeries) "s:" else "m:") + normalize(title) + "|" +
        (extractYear(title) ?: releaseYear?.takeIf { yearRegex.matches(it) } ?: "")

    /** Human label for a variant: the tags that were stripped, e.g. "4K • MULTISUB • mkv". */
    fun variantLabel(
        title: String,
        containerExtension: String?,
    ): String {
        val found = mutableListOf<String>()
        val upper = title.uppercase()
        for (tag in listOf(
            "4K",
            "UHD",
            "2160P",
            "1080P",
            "720P",
            "FHD",
            "HD",
            "SD",
            "HDR",
            "MULTISUB",
            "VOSTFR",
            "VF",
            "VO",
            "ARABIC",
            "ENGLISH",
            "FRENCH",
            "DUBBED",
            "SUBBED",
            "BLURAY",
            "WEB-DL",
            "WEBRIP",
            "HEVC",
            "X265",
            "CAM",
        )) {
            if (Regex("""(?<![A-Z0-9])${Regex.escape(tag)}(?![A-Z0-9])""").containsMatchIn(upper) && tag !in found) {
                if (tag == "2160P" && "4K" in found) continue
                if (tag == "UHD" && "4K" in found) continue
                if (tag == "HD" && ("FHD" in found || "1080P" in found)) continue
                found += tag
            }
        }
        if ("مترجم" in title) found += "مترجم"
        if ("مدبلج" in title) found += "مدبلج"
        containerExtension?.takeIf { it.isNotBlank() }?.let { found += it.lowercase() }
        return if (found.isEmpty()) "Standard" else found.joinToString(" • ")
    }
}

object FuzzySearch {
    /** Score 0 = no match. Higher is better: exact > prefix > token > subsequence > edit distance. */
    fun score(
        query: String,
        normalizedTitle: String,
    ): Int {
        val q = TitleNormalizer.normalize(query).ifBlank { query.lowercase().trim() }
        return scoreNormalized(q, normalizedTitle)
    }

    private fun scoreNormalized(
        q: String,
        normalizedTitle: String,
    ): Int {
        if (q.isBlank() || normalizedTitle.isBlank()) return 0
        if (normalizedTitle == q) return 1000
        if (normalizedTitle.startsWith(q)) return 900
        if (normalizedTitle.contains(q)) return 800
        val qTokens = q.split(' ').filter { it.isNotBlank() }
        val tTokens = normalizedTitle.split(' ').filter { it.isNotBlank() }
        if (qTokens.all { qt -> tTokens.any { it.startsWith(qt) } }) return 700
        if (qTokens.all { qt -> tTokens.any { it.contains(qt) } }) return 600
        // subsequence
        var i = 0
        val qCompact = q.replace(" ", "")
        for (c in normalizedTitle) if (i < qCompact.length && c == qCompact[i]) i++
        if (i == qCompact.length && qCompact.length >= 3) return 400
        // typo tolerance: every query token within edit distance of some title token
        if (qTokens.all { qt ->
                tTokens.any { tt -> editDistance(qt, tt, maxDist(qt)) <= maxDist(qt) }
            }
        ) {
            return 300
        }
        return 0
    }

    private fun maxDist(token: String): Int = when {
        token.length <= 3 -> 0
        token.length <= 5 -> 1
        else -> 2
    }

    fun editDistance(
        a: String,
        b: String,
        cap: Int,
    ): Int {
        if (kotlin.math.abs(a.length - b.length) > cap) return cap + 1
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                rowMin = minOf(rowMin, cur[j])
            }
            if (rowMin > cap) return cap + 1
            prev = cur
        }
        return prev[b.length]
    }

    /** Rank indices by score desc, then recency (added) desc. Query normalized once. */
    fun rank(
        query: String,
        normalizedTitles: List<String>,
        added: List<Long>,
    ): List<Int> {
        val q = TitleNormalizer.normalize(query).ifBlank { query.lowercase().trim() }
        return normalizedTitles.indices
            .map { it to scoreNormalized(q, normalizedTitles[it]) }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<Int, Int>> { it.second }.thenByDescending { added[it.first] })
            .map { it.first }
    }
}

object PinLogic {
    fun hash(
        pin: String,
        salt: String,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$salt:$pin".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun verify(
        pin: String,
        salt: String,
        expectedHash: String,
    ): Boolean = pin.isNotEmpty() && expectedHash.isNotEmpty() && hash(pin, salt) == expectedHash

    fun isValidPin(pin: String): Boolean = pin.length in 4..8 && pin.all { it.isDigit() }
}

object AdultFilter {
    private val markers =
        listOf(
            "adult",
            "xxx",
            "18+",
            "+18",
            "porn",
            "erotic",
            "erotica",
            "hentai",
            "nsfw",
            "for adults",
            "adults only",
            "sexy",
            "playboy",
            "brazzers",
            "onlyfans",
        )

    fun isAdultCategory(name: String): Boolean {
        val n = name.lowercase()
        return markers.any { it in n }
    }
}

object ExpiryWarning {
    enum class Level { NONE, SOON, URGENT, EXPIRED }

    /** SOON <=7d (settings), URGENT <=3d, EXPIRED past. Null expiry = NONE. */
    fun level(
        expDateSeconds: Long?,
        nowMillis: Long = System.currentTimeMillis(),
    ): Level {
        if (expDateSeconds == null || expDateSeconds <= 0) return Level.NONE
        val diff = expDateSeconds * 1000 - nowMillis
        val day = 24L * 60 * 60 * 1000
        return when {
            diff < 0 -> Level.EXPIRED
            diff <= 3 * day -> Level.URGENT
            diff <= 7 * day -> Level.SOON
            else -> Level.NONE
        }
    }

    fun settingsSuffix(
        expDateSeconds: Long?,
        nowMillis: Long = System.currentTimeMillis(),
    ): String = when (level(expDateSeconds, nowMillis)) {
        Level.EXPIRED -> " ⚠ EXPIRED — renew with your provider"
        Level.URGENT -> " ⚠ Expiring very soon — renew now"
        Level.SOON -> " ⚠ Expiring within a week"
        Level.NONE -> ""
    }
}

/** A saved Xtream login profile. Fields mirror the login settings. */
data class Profile(
    val name: String,
    val mode: String, // "link" or "separate"
    val link: String = "",
    val server: String = "",
    val username: String = "",
    val password: String = "",
)

// kotlin.io.encoding, because java.util.Base64 needs API 26 and minSdk is lower.
@OptIn(ExperimentalEncodingApi::class)
object ProfileStore {
    // Unit-separator delimited, fields Base64'd so any characters survive.
    private fun enc(s: String): String = Base64.encode(s.toByteArray(Charsets.UTF_8))

    private fun dec(s: String): String = runCatching {
        String(Base64.decode(s), Charsets.UTF_8)
    }.getOrDefault("")

    fun encode(profiles: List<Profile>): String = profiles.joinToString("\n") { p ->
        listOf(p.name, p.mode, p.link, p.server, p.username, p.password).joinToString("\u001f") { enc(it) }
    }

    fun decode(raw: String?): List<Profile> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lines().filter { it.isNotBlank() }.mapNotNull { line ->
            val parts = line.split("\u001f")
            if (parts.size != 6) return@mapNotNull null
            val f = parts.map { dec(it) }
            if (f[0].isBlank()) null else Profile(f[0], f[1], f[2], f[3], f[4], f[5])
        }
    }

    /** Migration: existing single login becomes the "Default" profile. */
    fun migrate(
        existing: List<Profile>,
        mode: String,
        link: String,
        server: String,
        username: String,
        password: String,
    ): List<Profile> {
        if (existing.isNotEmpty()) return existing
        val hasLogin =
            if (mode == "separate") {
                server.isNotBlank() && username.isNotBlank()
            } else {
                link.isNotBlank()
            }
        if (!hasLogin) return emptyList()
        return listOf(Profile("Default", mode, link, server, username, password))
    }

    fun upsert(
        profiles: List<Profile>,
        profile: Profile,
    ): List<Profile> = profiles.filterNot { it.name.equals(profile.name, ignoreCase = true) } + profile

    fun remove(
        profiles: List<Profile>,
        name: String,
    ): List<Profile> = profiles.filterNot { it.name.equals(name, ignoreCase = true) }
}

/**
 * Marks a title or episode link with the account it came from, so a saved entry
 * never plays another provider's stream. Links without a mark use the current login.
 */
object AccountTag {
    private const val MARK = "?pl="

    fun id(creds: XtreamCredentials): String = CatalogueCache.cacheKey(creds.server, creds.username)

    fun add(
        url: String,
        id: String?,
    ): String = if (id == null) url else url + MARK + id

    fun idOf(url: String): String? = url.substringAfter(MARK, "").ifEmpty { null }

    fun strip(url: String): String = url.substringBefore(MARK)
}

/** Keeps the series id on an episode link, so playback can check the parental lock. */
object SeriesTag {
    fun add(
        url: String,
        seriesId: String,
    ): String = "$url#$seriesId"

    fun idOf(url: String): String? = url.substringAfter('#', "").ifEmpty { null }

    fun strip(url: String): String = url.substringBefore('#')
}

/**
 * Disk-cache serialization for the catalogue. Tab-delimited, fields escaped.
 * Never contains the password; the cache key is a hash of server+username.
 */
object CatalogueCache {
    const val VERSION = 1
    const val MAX_BYTES = 80L * 1024 * 1024

    fun cacheKey(
        server: String,
        username: String,
    ): String {
        val digest =
            MessageDigest
                .getInstance("SHA-256")
                .digest("$server|$username".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    private fun esc(s: String?): String = (s ?: "")
        .replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun unesc(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> {
                        sb.append('\t')
                    }
                    'n' -> {
                        sb.append('\n')
                    }
                    'r' -> {
                        sb.append('\r')
                    }
                    '\\' -> {
                        sb.append('\\')
                    }
                    else -> {
                        sb.append(s[i])
                        sb.append(s[i + 1])
                    }
                }
                i += 2
            } else {
                sb.append(s[i])
                i++
            }
        }
        return sb.toString()
    }

    private fun nullable(s: String): String? = unesc(s).takeIf { it.isNotEmpty() }

    data class CachedCategory(
        val id: String,
        val name: String,
        val count: Int,
    )

    data class CachedItem(
        val id: String,
        val title: String,
        val poster: String?,
        val categoryIds: List<String>,
        val added: Long,
        val isSeries: Boolean,
        val rating: String?,
        val plot: String?,
        val genre: String?,
        val cast: String?,
        val director: String?,
        val releaseDate: String?,
        val containerExtension: String?,
    )

    data class CachedCatalogue(
        val fetchedAt: Long,
        val movieCategories: List<CachedCategory>,
        val seriesCategories: List<CachedCategory>,
        val movies: List<CachedItem>,
        val series: List<CachedItem>,
    )

    fun serialize(c: CachedCatalogue): String {
        val sb = StringBuilder()
        sb
            .append("EXTREMEIPTV-CACHE\t")
            .append(VERSION)
            .append('\t')
            .append(c.fetchedAt)
            .append('\n')

        fun cat(
            kind: String,
            cats: List<CachedCategory>,
        ) = cats.forEach {
            sb
                .append(kind)
                .append('\t')
                .append(esc(it.id))
                .append('\t')
                .append(esc(it.name))
                .append('\t')
                .append(it.count)
                .append('\n')
        }
        cat("MC", c.movieCategories)
        cat("SC", c.seriesCategories)

        fun item(it: CachedItem) {
            sb.append(if (it.isSeries) "S" else "M")
            listOf(
                it.id,
                it.title,
                it.poster ?: "",
                it.categoryIds.joinToString(","),
                it.added.toString(),
                it.rating ?: "",
                it.plot ?: "",
                it.genre ?: "",
                it.cast ?: "",
                it.director ?: "",
                it.releaseDate ?: "",
                it.containerExtension ?: "",
            ).forEach { f -> sb.append('\t').append(esc(f)) }
            sb.append('\n')
        }
        c.movies.forEach { item(it) }
        c.series.forEach { item(it) }
        return sb.toString()
    }

    fun deserialize(raw: String): CachedCatalogue? {
        return try {
            val lines = raw.lineSequence().iterator()
            if (!lines.hasNext()) return null
            val header = lines.next().split('\t')
            if (header.size != 3 || header[0] != "EXTREMEIPTV-CACHE") return null
            if (header[1].toIntOrNull() != VERSION) return null
            val fetchedAt = header[2].toLongOrNull() ?: return null
            val mc = mutableListOf<CachedCategory>()
            val sc = mutableListOf<CachedCategory>()
            val movies = mutableListOf<CachedItem>()
            val series = mutableListOf<CachedItem>()
            while (lines.hasNext()) {
                val line = lines.next()
                if (line.isEmpty()) continue
                val p = line.split('\t')
                when (p[0]) {
                    "MC", "SC" -> {
                        if (p.size == 4) {
                            val c = CachedCategory(unesc(p[1]), unesc(p[2]), p[3].toIntOrNull() ?: -1)
                            if (p[0] == "MC") mc += c else sc += c
                        }
                    }
                    "M", "S" -> {
                        if (p.size == 13) {
                            val item =
                                CachedItem(
                                    id = unesc(p[1]),
                                    title = unesc(p[2]),
                                    poster = nullable(p[3]),
                                    categoryIds = unesc(p[4]).split(',').filter { it.isNotEmpty() },
                                    added = p[5].toLongOrNull() ?: 0L,
                                    isSeries = p[0] == "S",
                                    rating = nullable(p[6]),
                                    plot = nullable(p[7]),
                                    genre = nullable(p[8]),
                                    cast = nullable(p[9]),
                                    director = nullable(p[10]),
                                    releaseDate = nullable(p[11]),
                                    containerExtension = nullable(p[12]),
                                )
                            if (item.isSeries) series += item else movies += item
                        }
                    }
                }
            }
            CachedCatalogue(fetchedAt, mc, sc, movies, series)
        } catch (e: Exception) {
            null
        }
    }
}
