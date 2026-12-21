import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "SubDubAnime"
    versionCode = 8
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "hi"
        baseUrl {
            custom("https://blakiteapi.xyz")
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}
