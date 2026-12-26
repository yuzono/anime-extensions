import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AsiaLiveAction"
    versionCode = 59
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://asialiveaction.com"
    }
}

dependencies {
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:vidaraextractor"))
    implementation(project(":lib:vidguardextractor"))
    implementation(project(":lib:vidmolyextractor"))
    implementation(project(":lib:vkextractor"))
}
