import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anime Saturn"
    versionCode = 17
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        name = "AnimeSaturn"
        lang = "it"
        baseUrl {
            mirrors(
                "https://www.animesaturn.net",
                "https://www.animemars.org",
            )
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
