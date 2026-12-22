import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Animesalt (Unoriginal)" // The repo uses wrong domain for this ext so just putting unoriginal until the ext is done for real domain .cx
    versionCode = 3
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
    implementation(project(":lib:abyssextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:vidmolyextractor"))
}
