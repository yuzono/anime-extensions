import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "NetMirror"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    // Keep in step with PLATFORMS in NetMirror.kt
    listOf("Netflix", "Prime Video", "Hotstar", "Disney", "Marvel", "Star Wars", "Pixar").forEach {
        source {
            name = it
            lang = "all"
            baseUrl = "https://net89.cc"
        }
    }
}

dependencies {
    implementation(project(":lib:cloudflareinterceptor"))
    implementation(project(":lib:playlistutils"))
}
