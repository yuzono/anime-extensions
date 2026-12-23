import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Animevost"
    versionCode = 13
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "ru"
        baseUrl = "https://animevost.org"
    }
    source {
        name = "Animevost Mirror"
        lang = "ru"
        baseUrl = "https://v14.vost.pw"
    }
}
