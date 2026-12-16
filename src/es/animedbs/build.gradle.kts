import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeDBS"
    versionCode = 2
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://www.animedbs.online"
    }
}

dependencies {
    implementation(project(":lib:dailymotionextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:i18n"))
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:rumbleextractor"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:voeextractor"))
}
