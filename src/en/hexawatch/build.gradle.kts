import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "HexaWatch"
    versionCode = 12
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            // Same catalog and servers on both; what differs is in Site.kt
            mirrors(
                "HexaWatch (hexa.su)" to "https://hexa.su",
                "Flixer (flixer.gd)" to "https://flixer.gd",
            )
        }
    }
}

dependencies {
    implementation(project(":lib:hlsdash"))
    implementation(project(":lib:playlistutils"))
}
