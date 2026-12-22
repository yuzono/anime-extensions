import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Castle TV"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "all"
        baseUrl {
            mirrors(
                "https://api.hlowb.com",
                "https://api.hwnou.com",
            )
        }
    }
}

dependencies {
    implementation(project(":lib:cryptoaes"))
}
