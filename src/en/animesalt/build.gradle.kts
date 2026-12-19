import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Animesalt"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "AnimeSalt"
        lang = "en"
        baseUrl {
            custom("https://animesalt.me")
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:vidmolyextractor"))
}
