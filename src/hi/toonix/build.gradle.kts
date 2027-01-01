import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Toonix"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "hi"
        baseUrl = "https://toonix.bond"
    }
}

dependencies {
    implementation(project(":lib:abyssextractor"))
    implementation(project(":lib:playlistutils"))
}
