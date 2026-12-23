import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Animex"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            // Same catalog and servers on both; the API hosts of each are in Animex.kt
            mirrors(
                "https://animex.one",
                "https://anidap.lol",
            )
        }
    }

    deeplink {
        path("/anime/..*")
        path("/info/..*")
        path("/watch")
        path("/watch/..*")
    }
}

dependencies {
    implementation(project(":lib:megaplayextractor"))
    implementation(project(":lib:playlistutils"))
}
