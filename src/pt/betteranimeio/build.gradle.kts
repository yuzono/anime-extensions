import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "BetterAnimeIo"
    versionCode = 2
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "dooplay"

    source {
        lang = "pt-BR"
        baseUrl = "https://betteranime.io"
    }
}

dependencies {
    implementation(project(":lib:bloggerextractor"))
}
