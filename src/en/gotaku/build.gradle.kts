import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Gotaku"
    versionCode = 11
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    // Mirror list: https://igotaku.to
    source {
        lang = "en"
        baseUrl {
            mirrors(
                "https://gotaku.to",
                "https://gotaku.ch",
                "https://gotaku.li",
            )
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
