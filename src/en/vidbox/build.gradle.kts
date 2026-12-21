import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Vidbox"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://vidbox.ac"
    }

    deeplink {
        path("/movie/..*")
        path("/tv/..*")
        path("/watch/movie/..*")
        path("/watch/tv/..*")
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:universalextractor"))
}
