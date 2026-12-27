import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "JetAnime"
    versionCode = 21
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "dooplay"

    source {
        lang = "fr"
        baseUrl = "https://ssl.jetanimes.com"
    }
}

dependencies {
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:unpacker"))
    implementation(project(":lib:playlistutils"))
}
