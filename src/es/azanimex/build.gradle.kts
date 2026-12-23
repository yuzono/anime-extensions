import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "az-animex"
    versionCode = 6
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://www.az-animex.com"
    }

    deeplink {
        path("/..*")
    }
}

dependencies {
    implementation(project(":lib:mediafireextractor"))
}
