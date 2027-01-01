import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimePlay"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "hi"
        baseUrl = "https://dub.animeplay.icu"
    }
}

dependencies {
    implementation(project(":lib:abyssextractor"))
    implementation(project(":lib:fireplayerextractor"))
    implementation(project(":lib:vidmolyextractor"))
}
