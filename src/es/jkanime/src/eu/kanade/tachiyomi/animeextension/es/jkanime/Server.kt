package eu.kanade.tachiyomi.animeextension.es.jkanime

import okhttp3.HttpUrl

/** A server of the episode page. [label] is also its value in the preferred server setting. */
internal enum class Server(
    val label: String,
    private val hosts: List<String> = emptyList(),
    private val paths: List<String> = emptyList(),
) {
    // The site's own players
    DESU("Desu", paths = listOf("/jkplayer/um", "/um.php")),
    MAGI("Magi", paths = listOf("/jkplayer/umv")),
    TENGU("Tengu", paths = listOf("/jkplayer/tengu")),
    DESUKA("Desuka", paths = listOf("/jkplayer/jk")), // Named "Xtreme S" on some episodes
    NOZOMI("Nozomi", paths = listOf("/jkplayer/um2", "/um2.php")),

    OKRU("Okru", hosts = listOf("ok.ru", "okru")),
    VOE("Voe", hosts = listOf("voe", "tubelessceliolymph", "simpulumlamerop", "urochsunloath", "nathanfromsubject", "yip.", "metagnathtuggers", "donaldlineelse")),
    FILEMOON("Filemoon", hosts = listOf("filemoon", "moonplayer", "moviesm4u", "files.im", "byse")),
    STREAMTAPE("StreamTape", hosts = listOf("streamtape", "stape", "shavetape")),
    MP4UPLOAD("Mp4Upload", hosts = listOf("mp4upload")),
    MIXDROP("Mixdrop", hosts = listOf("mixdrop", "mxdrop", "mdbekjwqa")),
    STREAMWISH("Streamwish", hosts = listOf("wish", "hgcloud", "kswplayer", "swhoi", "multimovies", "uqloads", "neko-stream", "swdyu", "iplayerhls", "streamgg")),
    DOODSTREAM("DoodStream", hosts = listOf("d-s.io", "dsvplay", "dood")),
    VIDHIDE("VidHide", hosts = listOf("vidhide")),
    MEDIAFIRE("Mediafire", hosts = listOf("mediafire")),
    MEGA("Mega", hosts = listOf("mega.nz")),
    ;

    val isPlayer get() = paths.isNotEmpty()

    companion object {
        fun find(url: HttpUrl, name: String): Server? = entries.firstOrNull { server ->
            server.hosts.any { it in url.host } || url.encodedPath.trimEnd('/') in server.paths
        } ?: entries.firstOrNull { it.label.equals(name, ignoreCase = true) }
    }
}
