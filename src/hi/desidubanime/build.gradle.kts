import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "DesiDubAnime"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "hi"
        baseUrl {
            custom("https://www.desidubanime.me")
        }
    }
}

dependencies {
    implementation(project(":lib:abyssextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:vidmolyextractor"))
}
