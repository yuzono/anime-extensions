import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Moflix-Stream"
    versionCode = 36
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "de"
        baseUrl = "https://moflix-stream.xyz"
    }

    deeplink {
        path("/titles/..*")
    }
}

dependencies {
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:uqloadextractor"))
    implementation(project(":lib:playlistutils"))
}
