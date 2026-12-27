package eu.kanade.tachiyomi.animeextension.en.animotvslash

/**
 * A server of the episode page, recognized by a part of its embed url or, as mirrors often move to
 * new hosts, by one of the [names] the site lists it under. [label] is its value in the settings.
 */
internal enum class Server(val label: String, private val urlPart: String, private val names: Set<String>) {
    ANIMO_P("ANIMO-P", "//player.animotv.ru/", setOf("ANIMO-P")),
    ANIMO_H("ANIMO-H", "/plyr-player/", setOf("ANIMO-H")),
    ANIMO_M("ANIMO-M", "/jw-player/", setOf("ANIMO-M")),
    ANIMO_D("ANIMO-D", "/vidstack-player/", setOf("ANIMO-D")),
    ANIMO("Animo", "//animotvslash.ru/watch/", setOf("Animo", "HD0", "Dual-Audio-CR")),
    MOON("Moon", "//byse", setOf("Moon")),
    VIDHIDE("VidHide", "//morencius.com/", setOf("VidHide", "VIDH")),
    VIDARA("Vidara", "//vidara.", setOf("Vidara", "VIDA")),
    HYDRAX("Hydrax", "//abyssplayer.com/", setOf("Hydrax")),
    MOLY("Moly", "//vidmoly.", setOf("Moly")),
    MP4UPLOAD("MP4", "mp4upload.com/", setOf("MP4")),
    WISH("Wish", "//hgcloud.to/", setOf("Wish")),
    MEGAPLAY("HD4", "//megaplay.buzz/", setOf("HD4")),
    ;

    companion object {
        /** Null for the servers no extractor supports. */
        fun of(name: String, url: String): Server? = entries.firstOrNull { it.urlPart in url }
            ?: entries.firstOrNull { server -> server.names.any { it.equals(name, ignoreCase = true) } }
    }
}

/** The start of the server's name on the episode page, "Sub - Moon". [value] is stored in the settings. */
internal enum class Audio(val label: String, val value: String) {
    SUB("Sub", "SUB"),
    SOFTSUB("SoftSub", "SOFTSUB"),
    DUB("Dub", "DUB"),
}
