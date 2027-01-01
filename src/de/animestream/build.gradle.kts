import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anime-Stream"
    versionCode = 5
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "de"
        id = 314593699490737069L
        baseUrl = "https://anime-stream.to"
    }

    deeplink {
        path("/anime-serien/..*")
        path("/anime-filme/..*")
    }
}
