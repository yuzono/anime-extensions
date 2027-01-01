import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Movies2Watch"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://movies2watchz.net"
    }
}

dependencies {
    implementation(project(":lib:hlsdash"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:vidmolyextractor"))
}
