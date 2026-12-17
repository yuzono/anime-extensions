import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimePahe"
    versionCode = 60
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            mirrors(
                "https://animepahe.pw",
            )
        }
    }
}

dependencies {
    implementation(project(":lib:unpacker"))
}
