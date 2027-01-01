import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Multimovies"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "hi"
        // The domain moves often
        baseUrl {
            custom("https://m1.multimovies.bar")
        }
    }
}

dependencies {
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:vidhideextractor"))
}
