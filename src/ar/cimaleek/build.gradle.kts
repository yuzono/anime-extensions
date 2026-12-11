import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Cimaleek"
    versionCode = 14
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "سيما ليك"
        lang = "ar"
        baseUrl = "https://m.cimaleek.pw"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
