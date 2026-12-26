package eu.kanade.tachiyomi.animeextension.en.wcotv

import eu.kanade.tachiyomi.multisrc.wcotheme.WcoTheme
import keiyoushi.annotation.Source

@Source
abstract class WcoTv : WcoTheme() {

    override val useOldIframeExtractor = true

    override val excludeRootUrlEntries = true
}
