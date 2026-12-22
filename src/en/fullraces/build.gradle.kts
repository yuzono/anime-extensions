import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Fullraces"
    versionCode = 12
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://fullraces.com")
        }
    }
}

dependencies {
    implementation(project(":lib:unpacker"))
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:dailymotionextractor"))
    implementation(project(":lib:byseextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:playlistutils"))
}
