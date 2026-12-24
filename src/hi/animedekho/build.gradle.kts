import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeDekho"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "hi"
        baseUrl = "https://animedekho.tv"
    }

    deeplink {
        path("/series/..*")
        path("/movie/..*")
    }
}

dependencies {
    implementation(project(":lib:abyssextractor"))
    implementation(project(":lib:fireplayerextractor"))
    implementation(project(":lib:vidmolyextractor"))
}
