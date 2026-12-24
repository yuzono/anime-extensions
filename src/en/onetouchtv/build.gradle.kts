import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "OneTouch TV"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://onetouchtv.xyz"
    }

    deeplink {
        path("/detail/..*")
    }
}

dependencies {
    implementation(project(":lib:cryptoaes"))
    implementation(project(":lib:playlistutils"))
}
