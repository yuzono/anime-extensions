import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "1MinDrama"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://1mindrama.net"
    }

    deeplink {
        path("/movie-detail/..*")
        path("/watching/..*")
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
