import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Arab Seed"
    versionCode = 36
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "عرب سيد"
        lang = "ar"
        baseUrl = "https://m.myseed.tv"
    }
}

dependencies {
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:voeextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:filemoonextractor"))
}
