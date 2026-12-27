import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "WIT ANIME"
    versionCode = 72
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "ar"
        // https://www.witanime.net is the index domain page
        baseUrl = "https://witanime.site"
    }
}

dependencies {
    implementation(project(":lib:dailymotionextractor"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:foursharedextractor"))
    implementation(project(":lib:googledriveextractor"))
    implementation(project(":lib:mediafireextractor"))
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:uqloadextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:youruploadextractor"))
    implementation("androidx.webkit:webkit:1.12.1") {
        // The app provides Kotlin. Bundled, R8 renames it, and the app no longer finds the source's suspend methods.
        isTransitive = false
    }
}
