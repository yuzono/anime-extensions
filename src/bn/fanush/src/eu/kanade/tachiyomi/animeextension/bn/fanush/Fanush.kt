package eu.kanade.tachiyomi.animeextension.bn.fanush

import eu.kanade.tachiyomi.multisrc.jellyfin.Jellyfin
import keiyoushi.annotation.Source

@Source
abstract class Fanush : Jellyfin() {
    override val defaultUsername = "pcl"
    override val defaultPassword = "pcl"
}
