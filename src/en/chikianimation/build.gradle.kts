import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Chikianimation"
    className = "Chikianimation"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://chikianimation.com"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:dailymotionextractor"))
    implementation(project(":lib:universalextractor"))
}
