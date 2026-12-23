package eu.kanade.tachiyomi.animeextension.en.hexawatch

/**
 * The mirrors of the extension. They run the same API, each on its own host.
 *
 * @property fingerprintLite constant sent by the site's own fetch wrapper on every source request
 * @property needsCapToken whether source requests need a token from [CapTokenProvider]
 */
enum class Site(
    val url: String,
    val apiHost: String,
    val fingerprintLite: String,
    val needsCapToken: Boolean,
) {
    HEXA("https://hexa.su", "https://theemoviedb.hexa.su", "e9136c41504646444", true),
    FLIXER("https://flixer.gd", "https://plsdontscrapemelove.flixer.gd", "b4f8a1fc72e8O5d63", false),
    ;

    /** Flixer has no details page to link to, only its player. */
    fun animeUrl(path: String): String = when (this) {
        HEXA -> "$url/details$path"
        FLIXER -> if (path.startsWith("/tv/")) "$url/watch$path/1/1" else "$url/watch$path"
    }
}
