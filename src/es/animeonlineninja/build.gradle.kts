import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anime Ninja"
    versionCode = 66
    contentWarning = ContentWarning.MIXED
    libVersion = "16"
    theme = "dooplay"

    source {
        lang = "es"
        baseUrl = "https://www.veranime.ninja"
        // Keeps the id of the former AnimeOnline.Ninja source so existing libraries carry over.
        id = 2765997893095141044L
    }
}

dependencies {
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:i18n"))
    implementation(project(":lib:luluextractor"))
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:mixdropextractor"))
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:savefileextractor"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:uqloadextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:voeextractor"))
}
