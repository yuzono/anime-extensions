import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "RoarZone"
    className = "RoarZone"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "jellyfin"

    source {
        lang = "bn"
        baseUrl = "https://play.roarzone.net"
    }
}
