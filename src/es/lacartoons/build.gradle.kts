import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "LACartoons"
    versionCode = 34
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://www.lacartoons.com"
    }
}

dependencies {
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:youruploadextractor"))
    implementation(project(":lib:sendvidextractor"))
}
