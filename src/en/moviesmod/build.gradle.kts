import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "MoviesMod"
    versionCode = 6
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "Movies Mod"
        lang = "en"
        baseUrl = "https://moviesmod.free"
    }
}

dependencies {
    implementation(project(":lib:drivelinkresolver"))
    implementation(project(":lib:playlistutils"))
}
