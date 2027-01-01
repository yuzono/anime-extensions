package eu.kanade.tachiyomi.animeextension.de.animestream

import kotlinx.serialization.Serializable

@Serializable
class TokenDto(val token: String? = null, val error: String? = null)

@Serializable
class EpisodesDto(val html: String)
