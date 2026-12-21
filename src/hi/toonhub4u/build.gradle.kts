import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Toonhub4u"
    versionCode = 16
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        id = 5182749372810482937L
        lang = "hi"
        baseUrl = "https://toonhub4u.co"
    }
}

dependencies {
    implementation(project(":lib:unpacker"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:synchrony"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:buzzheavierextractor"))
    implementation(project(":lib:m3u8server"))
}
