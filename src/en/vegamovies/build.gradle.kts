import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Vegamovies"
    versionCode = 37
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://vegamovies29.co.in")
        }
    }
}

dependencies {
    implementation(project(":lib:synchrony"))
    implementation(project(":lib:cloudflareinterceptor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:unpacker"))
}
