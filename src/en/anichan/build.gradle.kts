import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AniChan"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://anichan.to"
    }
}

dependencies {
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:playlistutils"))
}
