import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "4KHDHub"
    className = "FourKHDHub"
    versionCode = 14
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://4khdhub.one"
    }
}

dependencies {
    implementation(project(":lib:vidhideextractor"))
}
