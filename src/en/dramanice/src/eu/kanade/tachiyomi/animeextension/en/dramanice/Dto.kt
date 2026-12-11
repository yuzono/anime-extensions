package eu.kanade.tachiyomi.animeextension.en.dramanice

import kotlinx.serialization.Serializable

@Serializable
class PlayerSource(
    val file: String,
    val type: String? = null,
    val label: String? = null,
)

@Serializable
class PlayerTrack(
    val file: String,
    val label: String? = null,
    val kind: String? = null,
)
