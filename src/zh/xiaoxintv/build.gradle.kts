import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Xiaoxintv"
    versionCode = 4
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "小宝影院"
        lang = "zh"
        baseUrl = "https://ibaotv.com"
    }
}
