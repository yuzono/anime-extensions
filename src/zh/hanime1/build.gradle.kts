import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Hanime1.me"
    versionCode = 10
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "zh"
        baseUrl = "https://hanime1.me"
    }
}
