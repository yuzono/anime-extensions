import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Newgrounds"
    versionCode = 4
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://www.newgrounds.com"
    }

    deeplink {
        host("www.newgrounds.com")
        path("/portal/view/..*")
    }
}
