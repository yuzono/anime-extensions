import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "CinemaCity"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://cinemacity.cc"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:cloudflareinterceptor"))
}
