package eu.kanade.tachiyomi.animeextension.ar.witanime

private val FILE_EXTENSION_REGEX = Regex("""\.(zip|rar|7z|mp4|mkv|webm|avi|mov|m4v)\b""", RegexOption.IGNORE_CASE)
private val ARCHIVE_EXTENSIONS = setOf("zip", "rar", "7z")

/** Whether the last file extension in this link or page title is an archive's: "episode.rar - 1080p.mp4" is a video. */
fun String.isArchive(): Boolean = FILE_EXTENSION_REGEX.findAll(this).lastOrNull()?.groupValues?.get(1)?.lowercase() in ARCHIVE_EXTENSIONS
