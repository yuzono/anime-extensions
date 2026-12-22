package eu.kanade.tachiyomi.animeextension.en.fullraces

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeFilter
import org.jsoup.select.NodeFilter.FilterResult

internal enum class Server(val label: String) {
    OKRU("OK.ru"),
    DAILYMOTION("Dailymotion"),
    FILEMOON("Filemoon"),
    VIDARA("Vidara"),
    YOUTUBE("YouTube"),
    ;

    companion object {
        // Vidara's embeds also sit on ever-changing domains, told apart by their longer file codes
        private val VIDARA_PATH_REGEX = Regex("""^/[ev]/\w{13}$""")

        fun fromUrl(url: String): Server? {
            val httpUrl = url.toHttpUrlOrNull() ?: return null
            val host = httpUrl.host
            return when {
                host.isDomain("ok.ru") -> OKRU
                host.isDomain("dailymotion.com") -> DAILYMOTION
                host.isDomain("youtube.com") -> YOUTUBE
                host.startsWith("byse") || "filemoon" in host -> FILEMOON
                host.startsWith("vidara.") || VIDARA_PATH_REGEX.matches(httpUrl.encodedPath) -> VIDARA
                else -> null
            }
        }

        private fun String.isDomain(domain: String) = this == domain || endsWith(".$domain")
    }
}

internal class Player(val server: Server, val url: String, val note: String)

/** Something to watch on a race page, such as `Qualifying - July 3, 2026`, and its players. */
internal class Session(val name: String) {
    val players = mutableListOf<Player>()

    /** Identifies the session on its page. */
    val key = name.lowercase().replace(NON_ALPHANUMERIC_REGEX, "-").trim('-')

    private companion object {
        val NON_ALPHANUMERIC_REGEX = Regex("""[^a-z0-9]+""")
    }
}

internal class RacePage(val title: String, val sessions: List<Session>, val details: List<String>)

internal fun Document.parseRacePage(): RacePage {
    val title = selectFirst(".full_img img")!!.attr("title")
    val parser = RacePageParser()
    selectFirst(".fullstory")!!.filter(parser)
    return RacePage(title, parser.sessions.values.toList(), parser.details)
}

/**
 * The page's body is free text: lines naming a session, lines naming a server, and the players
 * they announce, as iframes or links. Everything else describes the race.
 */
private class RacePageParser : NodeFilter {
    val sessions = linkedMapOf<String, Session>()
    val details = mutableListOf<String>()

    private val line = StringBuilder()

    // The latest line that names a session, and the one that names a server
    private var sessionLine: String? = null
    private var serverLine = ""

    override fun head(node: Node, depth: Int): FilterResult {
        if (node is TextNode) line.append(node.text())
        if (node !is Element) return FilterResult.CONTINUE

        if (node.isBlock || node.normalName() == "br") endLine()
        return when {
            SKIPPED_CLASSES.any(node::hasClass) -> FilterResult.SKIP_ENTIRELY

            node.normalName() == "iframe" -> {
                endLine()
                addPlayer(node.absUrl("src"), label = "")
                FilterResult.SKIP_ENTIRELY
            }

            node.normalName() == "a" -> {
                val label = (node.selectFirst(".gp-src > b") ?: node).text()
                val isPlayer = addPlayer(node.absUrl("href"), label)
                if (isPlayer || node.hasClass("su-button")) FilterResult.SKIP_ENTIRELY else FilterResult.CONTINUE
            }

            else -> FilterResult.CONTINUE
        }
    }

    override fun tail(node: Node, depth: Int): FilterResult {
        if (node is Element && node.isBlock) endLine()
        return FilterResult.CONTINUE
    }

    private fun endLine() {
        val text = line.toString().replace(WHITESPACE_REGEX, " ").trim()
        line.clear()
        when {
            text.isEmpty() || BOILERPLATE_REGEX.containsMatchIn(text) -> return

            SESSION_REGEX.containsMatchIn(text) -> {
                sessionLine = text
                serverLine = ""
                // Only names a session if players follow, see addPlayer()
                details += text
            }

            SERVER_REGEX.containsMatchIn(text) -> serverLine = text

            else -> details += text
        }
    }

    private fun addPlayer(url: String, label: String): Boolean {
        val server = Server.fromUrl(url) ?: return false
        endLine()

        val isSessionLabel = SESSION_REGEX.containsMatchIn(label)
        val name = (if (isSessionLabel) label else sessionLine)?.replace(SERVER_SUFFIX_REGEX, "") ?: DEFAULT_SESSION
        sessionLine?.let(details::remove)

        val part = PART_REGEX.find(label) ?: PART_REGEX.find(serverLine)
        val note = listOfNotNull(
            (CHANNEL_REGEX.find(serverLine) ?: CHANNEL_REGEX.find(name))?.value,
            part?.let { "Part ${it.groupValues[1]}" },
            label.takeUnless { it.isEmpty() || isSessionLabel || part != null || SERVER_REGEX.containsMatchIn(it) },
        ).joinToString(" - ")
        val session = Session(name)
        val players = sessions.getOrPut(session.key) { session }.players
        // The newer player lists its first server twice, as a link and as an iframe
        if (players.none { it.url == url }) players += Player(server, url, note)
        return true
    }

    private companion object {
        const val DEFAULT_SESSION = "Full Replay"

        // Heading and hints of the site's newer player
        val SKIPPED_CLASSES = listOf("gp-top", "gp-load", "gp-foot")

        val WHITESPACE_REGEX = Regex("""\s+""")

        val BOILERPLATE_REGEX = Regex("""^-+$|^Disclaimer|^(?:You can )?watch\b|^Do not miss\b""", RegexOption.IGNORE_CASE)

        val SESSION_REGEX = Regex(
            """^(?:(?:Feature|Sprint|Free Practice|Practice|Qualifying|Pre.?Race|Post.?Race|Rally|Session|Episode|Highlights|F1 Show|Ted|MotoGP|Moto2|Moto3)\b|""" +
                """Race\b(?! details| session| \d+ of)|""" +
                """(?:January|February|March|April|May|June|July|August|September|October|November|December) \d)""",
            RegexOption.IGNORE_CASE,
        )

        private const val SERVER_NAMES = """OK(?:\.RU)?|DM|FM|GF|TopHD|Daily ?motion|Filemoon|YouTube"""

        val SERVER_REGEX = Regex(
            """^(?:#\d|(?:Server|Player|Part) ?#?\d|Link\b|Watch\b|(?:$SERVER_NAMES|F1TV|Sky ?Sports)\b)""",
            RegexOption.IGNORE_CASE,
        )

        // "Race 1 - May 23, 2026 Server #1", "Qualifying - July 3, 2026 - OK.RU", "Race - SkySports (DM)"
        val SERVER_SUFFIX_REGEX = Regex(
            """[\s\-(]*\b(?:(?:Server|Player)\b.*|(?:$SERVER_NAMES)\)?)$""",
            RegexOption.IGNORE_CASE,
        )

        val PART_REGEX = Regex("""\bPart ?(\d+)""", RegexOption.IGNORE_CASE)

        val CHANNEL_REGEX = Regex("""F1TV|Sky ?Sports""", RegexOption.IGNORE_CASE)
    }
}
