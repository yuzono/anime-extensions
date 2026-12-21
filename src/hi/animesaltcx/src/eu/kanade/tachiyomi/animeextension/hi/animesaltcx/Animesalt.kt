package eu.kanade.tachiyomi.animeextension.en.animesalt

import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.multisrc.torofilm.ToroFilm
import keiyoushi.annotation.Source

@Source
abstract class Animesalt : ToroFilm() {

    // Episodes saved from animesalt.me, which earlier versions used, are "<series path>#<slug>"
    // and have no match on this site
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        if ('#' in episode.url) throw Exception("This episode is from the old AnimeSalt site: refresh the episode list, or migrate the entry")
        return super.fetchHosterList(episode)
    }
}
