import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "French Anime"
    versionCode = 38
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "datalifeengine"

    source {
        lang = "fr"
        baseUrl = "https://ww1.french-anime.com"
    }
}

dependencies {
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:vidoextractor"))
    implementation(project(":lib:uqloadextractor"))
    implementation(project(":lib:vudeoextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:upstreamextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:sibnetextractor"))
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:streamhubextractor"))
    implementation(project(":lib:vidmolyextractor"))
    implementation(project(":lib:voeextractor"))
    implementation(project(":lib:luluextractor"))
}
