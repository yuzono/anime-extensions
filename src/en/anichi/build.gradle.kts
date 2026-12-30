import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anichi"
    versionCode = 3
    contentWarning = ContentWarning.MIXED
    libVersion = "16"
    theme = "anikototheme"

    source {
        lang = "en"
        // https://megaplay.buzz/domains
        baseUrl = "https://anichi.cz"
    }
}
