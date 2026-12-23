package eu.kanade.tachiyomi.animeextension.ar.witanime

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val FILE_EXTENSION_REGEX = Regex("""\.(zip|rar|7z|mp4|mkv|webm|avi|mov|m4v)\b""", RegexOption.IGNORE_CASE)
private val ARCHIVE_EXTENSIONS = setOf("zip", "rar", "7z")

/**
 * Whether the last file extension in this link or page title is an archive's: "episode.rar - 1080p.mp4" is a video.
 * A link's query only counts when its path has no file extension.
 */
fun String.isArchive(): Boolean {
    val url = toHttpUrlOrNull() ?: return lastFileExtension() in ARCHIVE_EXTENSIONS
    return (url.encodedPath.lastFileExtension() ?: url.encodedQuery?.lastFileExtension()) in ARCHIVE_EXTENSIONS
}

private fun String.lastFileExtension(): String? = FILE_EXTENSION_REGEX.findAll(this).lastOrNull()?.groupValues?.get(1)?.lowercase()
