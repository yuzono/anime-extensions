import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AsyaAnimeleri"
    versionCode = 23
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "animestream"

    source {
        lang = "tr"
        baseUrl = "https://asyaanimeleri.top"
    }
}

dependencies {
    implementation(project(":lib:abyssextractor"))
    implementation(project(":lib:dailymotionextractor"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:fireplayerextractor"))
    implementation(project(":lib:googledriveextractor"))
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:rumbleextractor"))
    implementation(project(":lib:sibnetextractor"))
    implementation(project(":lib:vidmolyextractor"))
    implementation(project(":lib:vkextractor"))
    implementation(project(":lib:voeextractor"))
}
