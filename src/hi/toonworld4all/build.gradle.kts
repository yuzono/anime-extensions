import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "ToonWorld4All"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "hi"
        baseUrl = "https://toonworld4all.me"
    }
}

dependencies {
    implementation(project(":lib:gdflixextractor"))
    implementation(project(":lib:hubcloudextractor"))
}
