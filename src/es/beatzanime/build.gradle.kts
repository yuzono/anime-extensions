import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "BeatZ Anime"
    versionCode = 6
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://www.beatz-anime.net"
    }

    deeplink {
        path("/bd/..*")
        path("/web/..*")
        path("/ova-peliculas/..*")
    }
}
