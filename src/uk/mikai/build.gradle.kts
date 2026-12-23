import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Mikai"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "uk"
        baseUrl = "https://mikai.me"
    }
}

dependencies {
    implementation(project(":lib:universalextractor"))
}
