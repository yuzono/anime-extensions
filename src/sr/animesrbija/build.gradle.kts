import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anime Srbija"
    versionCode = 27
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "sr"
        baseUrl = "https://www.animesrbija.com"
    }

    deeplink {
        path("/anime/..*")
    }
}

dependencies {
    implementation(project(":lib:filemoonextractor"))
}
