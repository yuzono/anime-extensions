import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "NetMovie"
    className = "NetMovie"
    versionCode = 7
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://pc.netmovie.site"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
