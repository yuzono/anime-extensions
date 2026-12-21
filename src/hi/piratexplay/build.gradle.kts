import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "PirateXPlay"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "torofilm"

    source {
        lang = "hi"
        baseUrl = "https://piratexplay.cc"
    }
}

dependencies {
    implementation(project(":lib:voeextractor"))
}
