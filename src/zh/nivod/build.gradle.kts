import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Nivod"
    versionCode = 3
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "泥视频"
        lang = "zh"
        baseUrl = "https://www.nivod.cc"
    }
}
