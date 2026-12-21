import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Moviewala"
    versionCode = 15
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://moviewala.tv")
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
