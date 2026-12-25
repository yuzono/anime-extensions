import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "GoPlay"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            mirrors("https://goplay.su", "https://goplay.ml")
        }
    }

    deeplink {
        host("goplay.su")
        host("goplay.ml")
        path("/..*/..*")
    }
}
