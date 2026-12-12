import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "RouVideo"
    versionCode = 16
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    listOf("all", "zh", "en", "vi").forEach {
        source {
            name = "肉視頻"
            lang = it
            baseUrl {
                mirrors(
                    "https://rou.video/home",
                    "https://rouvb2.xyz/home",
                )
            }
        }
    }

    deeplink {
        host("rou.video")
        host("rouvb2.xyz")
        path("/t/.*")
        path("/v/.*")
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:i18n"))
}
