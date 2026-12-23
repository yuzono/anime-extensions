import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anime4up"
    versionCode = 87
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "Anime4Up"
        lang = "ar"
        baseUrl = "https://animee4up.com"
    }
}

dependencies {
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:foursharedextractor"))
    implementation(project(":lib:gdriveplayerextractor"))
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:uqloadextractor"))
    implementation(project(":lib:vidbomextractor"))
    implementation(project(":lib:voeextractor"))
}
