import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeSalt"
    versionCode = 2
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "torofilm"

    source {
        name = "AnimeSalt"
        lang = "en"
        baseUrl {
            custom("https://animesalt.cx")
        }
    }
}
