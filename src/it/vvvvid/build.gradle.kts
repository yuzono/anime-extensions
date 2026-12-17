import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "VVVVID"
    versionCode = 3
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "it"
        baseUrl = "https://www.vvvvid.it"
    }
}
