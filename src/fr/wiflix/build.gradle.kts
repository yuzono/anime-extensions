import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Wiflix"
    versionCode = 33
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "datalifeengine"

    source {
        lang = "fr"
        baseUrl = "https://flemmix.channel"
    }
}

dependencies {
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:vidoextractor"))
    implementation(project(":lib:uqloadextractor"))
    implementation(project(":lib:streamdavextractor"))
    implementation(project(":lib:vudeoextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:upstreamextractor"))
    implementation(project(":lib:voeextractor"))
    implementation(project(":lib:mixdropextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:vidmolyextractor"))
    implementation(project(":lib:streamwishextractor"))
}
