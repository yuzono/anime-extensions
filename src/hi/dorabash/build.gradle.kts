import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "DoraBash"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "hi"
        baseUrl = "https://dorabash.in"
    }
}

dependencies {
    implementation(project(":lib:abyssextractor"))
    implementation(project(":lib:filemoonextractor"))
}
