import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "MetroSeries"
    versionCode = 41
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://www3.seriesmetro.net"
    }
}

dependencies {
    implementation(project(":lib:fastreamextractor"))
}
