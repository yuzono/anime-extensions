package eu.kanade.tachiyomi.animeextension.en.myasiantv

import kotlinx.serialization.Serializable

@Serializable
class PlayerSourceDto(
    val ok: Boolean = false,
    val src: String? = null,
    val list: List<String> = emptyList(),
)

@Serializable
class PlayerSubtitleDto(
    val lang: String? = null,
    val url: String? = null,
)

@Serializable
class KisskhSubtitleDto(
    val url: String? = null,
    val label: String? = null,
)
