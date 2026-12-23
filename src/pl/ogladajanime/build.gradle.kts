import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "OgladajAnime"
    versionCode = 8
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "pl"
        baseUrl = "https://ogladajanime.pl"
    }
}
