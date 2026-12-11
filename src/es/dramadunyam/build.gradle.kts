import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Drama Dunyam"
    versionCode = 2
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://dramadunyam.com/es"
    }
}

dependencies {
    implementation(project(":lib:i18n"))
}
