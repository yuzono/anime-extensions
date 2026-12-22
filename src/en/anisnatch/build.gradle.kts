import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AniSnatch"
    versionCode = 2
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://anisnatch.cz"
    }

    deeplink {
        path("/anime/..*")
        path("/watch/..*")
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:megaplayextractor"))
    implementation(project(":lib:flixcloudextractor"))
}
