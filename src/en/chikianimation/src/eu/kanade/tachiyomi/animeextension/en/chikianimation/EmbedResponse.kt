package eu.kanade.tachiyomi.animeextension.en.chikianimation

import kotlinx.serialization.Serializable

// The resolver answers {"e":1} when it rejects a token, so the url is optional
@Serializable
class EmbedResponse(
    val u: String? = null,
)
