import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "EnNovelas"
    versionCode = 31
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "EnNovelas"
        lang = "es"
        baseUrl = "https://l.ennovelas-tv.com"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:unpacker"))
    implementation(project(":lib:uqloadextractor"))
    implementation(project(":lib:vkextractor"))
}
