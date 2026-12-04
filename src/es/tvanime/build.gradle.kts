import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "TVAnime"
    versionCode = 2
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://tvanime.tv"
    }
}

dependencies {
    implementation(project(":lib:voeextractor"))
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:youruploadextractor"))
}
