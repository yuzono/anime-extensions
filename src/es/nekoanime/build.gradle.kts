import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "NekoAnime"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    source {
        lang = "es"
        baseUrl = "https://nekoanime.mx"
    }
}
