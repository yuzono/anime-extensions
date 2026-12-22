import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Tooniboy"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "torofilm"

    source {
        lang = "hi"
        baseUrl {
            custom("https://tooniboy.xyz")
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:vidaraextractor"))
    implementation(project(":lib:voeextractor"))
}
