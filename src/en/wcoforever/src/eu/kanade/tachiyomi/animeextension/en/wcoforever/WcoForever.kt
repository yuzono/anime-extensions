package eu.kanade.tachiyomi.animeextension.en.wcoforever

import eu.kanade.tachiyomi.multisrc.wcotheme.WcoTheme
import keiyoushi.annotation.Source

@Source
abstract class WcoForever : WcoTheme() {

    override val episodeFallbackTitleSelector = ".baslikCell"
}
