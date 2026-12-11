import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Animostream"
    className = "Animostream"
    versionCode = 6
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://www.animostream.xyz"
    }
}

dependencies {
    implementation(project(":lib:synchrony"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:unpacker"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:playlistutils"))
}
