import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "JPFilms"
    versionCode = 7
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "en"
        // Moved from jp-films.com, which redirects here
        baseUrl = "https://kodasusaka.com"
    }

    deeplink {
        path("/watch/..*")
    }
}
