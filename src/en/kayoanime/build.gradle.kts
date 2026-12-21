import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Kayoanime"
    versionCode = 15
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        id = 203922289858257167L
        baseUrl = "https://kayoanime.com"
    }
}

dependencies {
    implementation(project(":lib:googledriveextractor"))
}
