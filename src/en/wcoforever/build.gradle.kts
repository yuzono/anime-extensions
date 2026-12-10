import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "WcoForever"
    versionCode = 3
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "wcotheme"

    source {
        lang = "en"
        baseUrl = "https://www.wcoforever.net"
    }
}
