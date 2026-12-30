import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "ZinkMovies"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://new3.zinkmovies.casa")
        }
    }
}

dependencies {
    implementation(project(":lib:pixeldrainextractor"))
}
