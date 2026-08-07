import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeHeaven"
    className = "AnimeHeaven"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://animeheaven.me"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
