import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AniSnatch"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            mirrors(
                "https://anisnatch.cz",
                "https://anisnatch.top",
            )
        }
    }
}

dependencies {
    implementation(project(":lib:universalextractor"))
}
