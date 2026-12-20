import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Hentai Saturn"
    versionCode = 8
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "HentaiSaturn"
        lang = "it"
        baseUrl = "https://www.hentaisaturn.tv"
    }
}
