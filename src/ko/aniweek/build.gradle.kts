import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Aniweek"
    versionCode = 22
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "ko"
        baseUrl = "https://a101.aniweek.com"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
