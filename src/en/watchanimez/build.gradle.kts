import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "WatchAnimeZ"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://watchanimez.me"
    }

    deeplink {
        path("/anime/..*")
        path("/watch/..*")
    }
}

dependencies {
    implementation(project(":lib:flixcloudextractor"))
    implementation(project(":lib:megaplayextractor"))
    implementation(project(":lib:voeextractor"))
}
