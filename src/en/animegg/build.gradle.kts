import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeGG"
    versionCode = 4
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    deeplink {
        host("www.animegg.org")
        host("animegg.org")
        path("/series/..*")
        path("/..*-episode-..*")
    }

    source {
        lang = "en"
        baseUrl = "https://www.animegg.org"
    }
}
