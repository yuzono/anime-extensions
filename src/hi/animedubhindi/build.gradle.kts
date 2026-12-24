import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeDubHindi"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "hi"
        baseUrl = "https://www.animedubhindi.link"
    }
}

dependencies {
    implementation(project(":lib:gdflixextractor"))
    implementation(project(":lib:hubcloudextractor"))
}
