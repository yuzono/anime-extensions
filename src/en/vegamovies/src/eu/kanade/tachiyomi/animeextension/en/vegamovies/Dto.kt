package eu.kanade.tachiyomi.animeextension.en.vegamovies

import kotlinx.serialization.Serializable

@Serializable
class PlayerConfig(
    val file: String,
    val key: String,
    val href: String,
)

/** One audio track of the HDVB player, kept in [eu.kanade.tachiyomi.animesource.model.Hoster.internalData]. */
@Serializable
class PlayerTrack(
    val playlistUrl: String,
    val key: String,
    val referer: String,
    val language: String,
)

@Serializable
class FastDlFile(
    val ok: Boolean = false,
    val url: String? = null,
    val size: String? = null,
)
