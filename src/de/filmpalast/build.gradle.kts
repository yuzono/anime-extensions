import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "FilmPalast"
    versionCode = 30
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "de"
        baseUrl = "https://filmpalast.to"
    }
}

dependencies {
    implementation(project(":lib:voeextractor"))
}
