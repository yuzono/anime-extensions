import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Oploverz"
    versionCode = 31
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "id"
        // Portal: https://oploverz.mov
        baseUrl = "https://aku.oploverz.diy"
    }
}

dependencies {
    implementation(project(":lib:bloggerextractor"))
    implementation(project(":lib:dailymotionextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:unpacker"))
    implementation(project(":lib:universalextractor"))
}
