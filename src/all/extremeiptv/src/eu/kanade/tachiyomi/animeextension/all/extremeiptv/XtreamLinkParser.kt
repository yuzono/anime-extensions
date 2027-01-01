package eu.kanade.tachiyomi.animeextension.all.extremeiptv

import java.net.URLDecoder

/** Xtream Codes login details. [server] has no trailing slash, e.g. http://host:8080 */
data class XtreamCredentials(
    val server: String,
    val username: String,
    val password: String,
)

/**
 * Parses the login forms Xtream providers hand out:
 *  - http://host:port/get.php?username=X&password=Y&type=m3u_plus
 *  - http://host:port/player_api.php?username=X&password=Y
 *  - http://host:port/username/password/12345.ts   (also /movie/user/pass/id.mkv etc.)
 *  - host:port with separate username/password fields
 */
object XtreamLinkParser {
    private val scriptNames = setOf("get.php", "player_api.php", "xmltv.php", "panel_api.php")
    private val streamDirs = setOf("movie", "series", "live")
    private val loginLink = Regex("""(?i)[?&]username=|/(movie|series|live)/[^/]+/[^/]+""")

    fun parseLink(raw: String?): XtreamCredentials? {
        var input = raw?.trim().orEmpty()
        if (input.isEmpty()) return null
        if (!input.contains("://")) input = "http://$input"

        val schemeEnd = input.indexOf("://")
        val scheme = input.substring(0, schemeEnd).lowercase()
        if (scheme != "http" && scheme != "https") return null
        var rest = input.substring(schemeEnd + 3)

        // Split query string
        var query: String? = null
        val qIndex = rest.indexOf('?')
        if (qIndex >= 0) {
            query = rest.substring(qIndex + 1).substringBefore('#')
            rest = rest.substring(0, qIndex)
        }
        rest = rest.substringBefore('#')

        val slash = rest.indexOf('/')
        val authority = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash + 1) else ""
        if (authority.isBlank() || (authority.contains('@') && authority.substringAfter('@').isBlank())) return null
        val hostPort = authority.substringAfter('@')
        if (hostPort.isBlank()) return null

        // In a path "+" is a literal plus, not a space as it is in a query.
        val segments = path.split('/').filter { it.isNotEmpty() }.map { decode(it.replace("+", "%2B")) }

        // Query-param form
        val params = parseQuery(query)
        val qUser = params["username"]?.takeIf { it.isNotBlank() }
        val qPass = params["password"]?.takeIf { it.isNotBlank() }
        if (qUser != null && qPass != null) {
            val prefix = segments.filterNot { it.lowercase() in scriptNames }
            val server = buildServer(scheme, hostPort, prefix)
            return XtreamCredentials(server, qUser, qPass)
        }

        // Path form: [prefix/][movie|series|live/]username/password[/...]
        val dirIndex = segments.indexOfFirst { it.lowercase() in streamDirs }
        val credStart =
            when {
                dirIndex >= 0 -> dirIndex + 1
                segments.isNotEmpty() && segments.last().lowercase() in scriptNames -> return null
                else -> 0
            }
        if (segments.size >= credStart + 2) {
            val username = segments[credStart]
            var password = segments[credStart + 1]
            // A trailing file extension on the password segment only happens in
            // two-segment links like /user/pass.m3u — strip known playlist exts.
            if (segments.size == credStart + 2) {
                password = password.removeSuffix(".m3u").removeSuffix(".m3u8")
            }
            if (username.isNotBlank() && password.isNotBlank() &&
                username.lowercase() !in scriptNames
            ) {
                val prefix = if (dirIndex > 0) segments.subList(0, dirIndex) else emptyList()
                return XtreamCredentials(buildServer(scheme, hostPort, prefix), username, password)
            }
        }
        return null
    }

    /** Separate-fields form: server may be "host:port", "http://host:port" or a full link. */
    fun parseSeparate(
        serverInput: String?,
        username: String?,
        password: String?,
    ): XtreamCredentials? {
        val user = username?.trim().orEmpty()
        val pass = password?.trim().orEmpty()
        var server = serverInput?.trim().orEmpty()
        if (server.isEmpty() || user.isEmpty() || pass.isEmpty()) return null
        // If they pasted a whole login link into the server field, use its server part.
        // A plain base path such as /panel/api must stay.
        if (loginLink.containsMatchIn(server)) {
            parseLink(server)?.let { return XtreamCredentials(it.server, user, pass) }
        }
        if (!server.contains("://")) server = "http://$server"
        server = server.substringBefore('?').substringBefore('#').trimEnd('/')
        // Drop any script/path tail they may have left on the server field.
        val schemeEnd = server.indexOf("://")
        val afterScheme = server.substring(schemeEnd + 3)
        if (afterScheme.contains('/') && afterScheme.substringAfterLast('/').lowercase() in scriptNames) {
            server = server.substringBeforeLast('/')
        }
        if (server.substringAfter("://").isBlank()) return null
        return XtreamCredentials(server, user, pass)
    }

    /** Shown under a login whose server is plain HTTP. Such logins stay allowed. */
    fun httpWarning(server: String?): String = if (server?.startsWith("http://", ignoreCase = true) == true) {
        "\n⚠ Not encrypted (http). Use https:// if your provider supports it."
    } else {
        ""
    }

    private fun buildServer(
        scheme: String,
        hostPort: String,
        prefix: List<String>,
    ): String {
        val base = "$scheme://$hostPort"
        return if (prefix.isEmpty()) base else base + "/" + prefix.joinToString("/")
    }

    private fun parseQuery(query: String?): Map<String, String> {
        if (query.isNullOrEmpty()) return emptyMap()
        return query
            .split('&')
            .mapNotNull { pair ->
                val eq = pair.indexOf('=')
                if (eq <= 0) null else decode(pair.substring(0, eq)).lowercase() to decode(pair.substring(eq + 1))
            }.toMap()
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (e: Exception) {
        s
    }
}
