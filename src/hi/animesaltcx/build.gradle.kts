import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeSalt"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "torofilm"

    source {
        lang = "hi"
        baseUrl {
            custom("https://animesalt.cx")
        }
    }
}
