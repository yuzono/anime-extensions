import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Xfani"
    versionCode = 10
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "稀饭动漫"
        lang = "zh"
        baseUrl = "https://anime.xifanacg.com"
    }
}
