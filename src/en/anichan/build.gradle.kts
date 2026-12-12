import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AniChan"
    className = "Anichan"
    versionCode = 5
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://anichan.net"
    }
}

dependencies {
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:playlistutils"))
}
