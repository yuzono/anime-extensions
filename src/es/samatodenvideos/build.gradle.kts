import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Samato's Den: Videos"
    versionCode = 4
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://samatoden.blogspot.com"
    }
}

dependencies {
    implementation(project(":lib:hlsdash"))
    implementation(project(":lib:playlistutils"))
}
