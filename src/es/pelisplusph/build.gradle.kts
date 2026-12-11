import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "PelisPlusPh"
    versionCode = 85
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "pelisplus"

    source {
        lang = "es"
        baseUrl = "https://pelisplushd.la"
    }
}
