import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Movie4k"
    versionCode = 22
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "de"
        baseUrl = "https://movie4k.stream"
    }
}

dependencies {
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:voeextractor"))
}
