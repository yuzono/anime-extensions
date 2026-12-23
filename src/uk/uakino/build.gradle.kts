import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "UAKino"
    versionCode = 8
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "uk"
        baseUrl = "https://uakino.best"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
