import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "LocoPelis"
    versionCode = 48
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://www.locopelis.com"
    }
}

dependencies {
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:vidhideextractor"))
}
