package eu.kanade.tachiyomi.animeextension.es.locopelis

import kotlinx.serialization.Serializable

@Serializable
class PlayerDto(
    val status: Int,
    val url: String? = null,
)
