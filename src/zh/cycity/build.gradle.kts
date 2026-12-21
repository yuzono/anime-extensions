import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Cycity"
    versionCode = 5
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "次元城动漫"
        lang = "zh"
        baseUrl = "https://www.cycani.org"
    }
}

dependencies {
    implementation(project(":lib:cryptoaes"))
}
