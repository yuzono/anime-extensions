package eu.kanade.tachiyomi.animeextension.en.cinemacity

import kotlinx.serialization.Serializable

/** A Playerjs playlist entry: a season with its episodes in [folder], or a playable [file]. */
@Serializable
class PlayerItem(
    val title: String = "",
    val file: String? = null,
    val subtitle: String? = null,
    val folder: List<PlayerItem>? = null,
)

/** What [CinemaCity.fetchVideoList] needs: the Playerjs `file` value and its subtitle list. */
@Serializable
class HosterData(
    val file: String,
    val subtitle: String = "",
)
