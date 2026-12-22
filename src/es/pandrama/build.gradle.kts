import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Pandrama"
    versionCode = 16
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://pandrama.eu"
    }
}

dependencies {
    implementation(project(":lib:abyssextractor"))
    implementation(project(":lib:dailymotionextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:luluextractor"))
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:vkextractor"))
    implementation(project(":lib:youtubeextractor"))
}
