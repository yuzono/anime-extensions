package eu.kanade.tachiyomi.animeextension.all.debridindex.dto

import kotlinx.serialization.Serializable

// Root
@Serializable
class RootFiles(
    val metas: List<Meta>? = null,
)

@Serializable
class SubFiles(
    val meta: Meta? = null,
)

@Serializable
class Meta(
    val id: String,
    val name: String,
    val videos: List<Video>? = null,
)

@Serializable
class Video(
    val title: String,
    val released: String? = null,
    val streams: List<Stream>,
)

@Serializable
class Stream(
    val url: String,
)
