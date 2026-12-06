import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Animenosub"
    versionCode = 26
    contentWarning = ContentWarning.MIXED
    libVersion = "14"
    theme = "animestream"

    source {
        lang = "en"
        baseUrl = "https://animenosub.to"
    }
}

dependencies {
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:vidmolyextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:unpacker"))
}
