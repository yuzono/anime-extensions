package eu.kanade.tachiyomi.animeextension.en.movies2watch

import eu.kanade.tachiyomi.animesource.model.Track
import kotlinx.serialization.Serializable

/** An entry of the JSON list a Vidmoly link names in its `subget` parameter. */
@Serializable
class SubtitleDto(
    private val file: String,
    private val label: String,
) {
    fun toTrack() = Track(file, label)
}

/** An entry of the `/wyzie` list of Vidcore and Vidfast. */
@Serializable
class WyzieSubtitleDto(
    private val url: String,
    private val display: String,
) {
    fun toTrack() = Track(url, display)
}
