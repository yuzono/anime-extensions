package eu.kanade.tachiyomi.animeextension.es.mundodonghua

/** A server of the episode page, found by the id of its [tab]. [label] is also its value in the preferred server setting. */
internal enum class Server(val label: String, val tab: String) {
    DMPRO("Dmpro", "dmpro"),
    FILEMOON("Filemoon", "fmoon"),
    VOE("Voe", "amagi"),
    VIDHIDE("VidHide", "vhide"),
    STREAMWISH("StreamWish", "swish"),
}
