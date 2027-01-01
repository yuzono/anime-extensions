import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "TRAnimeCI"
    versionCode = 14
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "tr"
        baseUrl = "https://tranimaci.com"
    }

    deeplink {
        path("/anime/..*")
        path("/series/..*")
        path("/video/..*")
    }
}
