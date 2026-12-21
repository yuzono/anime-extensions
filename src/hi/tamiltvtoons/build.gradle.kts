import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "TamilTvToons"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "hi"
        baseUrl = "https://v1.tamiltvtoons.sbs"
    }
}

dependencies {
    implementation(project(":lib:gdflixextractor"))
    implementation(project(":lib:hubcloudextractor"))
}
