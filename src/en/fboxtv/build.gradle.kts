import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "FboxTV"
    versionCode = 2
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://fboxtv.bz")
        }
    }
}

dependencies {
    implementation(project(":lib:hlsdash"))
    implementation(project(":lib:universalextractor"))
}
