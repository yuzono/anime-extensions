import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeIndo"
    versionCode = 38
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "id"
        baseUrl = "https://animeindo.skin"
    }

    deeplink {
        path("/tv-show/..*")
        path("/movie/..*")
        path("/episode/..*")
    }
}

dependencies {
    implementation(project(":lib:dailymotionextractor"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:vidguardextractor"))
    implementation(project(":lib:vidhideextractor"))
}
