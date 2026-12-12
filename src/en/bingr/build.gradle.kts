import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Bingr"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        // Current domains are listed at https://bingr.fans/
        baseUrl {
            mirrors(
                "https://bingr.ac",
                "https://bingr.st",
            )
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
