import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Miruro.tv"
    versionCode = 13
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    // Domain list: https://www.miruro.com/#domains
    source {
        lang = "en"
        baseUrl {
            mirrors(
                "https://www.miruro.tv",
                "https://www.miruro.to",
                "https://www.miruro.bz",
                "https://www.miruro.cx",
            )
        }
    }

    deeplink {
        path("/watch/..*")
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
