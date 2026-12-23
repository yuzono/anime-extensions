import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anixart"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "ru"
        baseUrl = "https://anixart-app.com"
    }
}

dependencies {
    implementation(project(":lib:kodikextractor"))
    implementation(project(":lib:universalextractor"))
}
