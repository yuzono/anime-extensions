import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Animex"
    versionCode = 1069
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        id = 7391826450193847201L
        lang = "all"
        baseUrl = "https://animex.one"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:m3u8server"))
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
