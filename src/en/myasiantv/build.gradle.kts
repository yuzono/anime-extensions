import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Myasiantv"
    versionCode = 2
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "MyAsianTV"
        lang = "en"
        baseUrl {
            custom("https://myasiantv.com.lv")
        }
    }
}

dependencies {
    implementation(project(":lib:cryptoaes"))
    implementation(project(":lib:hlsdash"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:universalextractor"))
}
