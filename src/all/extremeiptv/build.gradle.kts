import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Extreme IPTV"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "all"
        // Placeholder: the class returns the user's own server
        baseUrl = "http://localhost"
    }
}
