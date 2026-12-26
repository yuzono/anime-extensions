import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Watchroo"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://watchroo.com"
    }

    deeplink {
        path("/movie/..*")
        path("/tv/..*")
        path("/player")
    }
}
