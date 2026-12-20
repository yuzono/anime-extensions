import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Kuronime"
    versionCode = 16
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "id"
        // https://kuronime.net is the index page (portal)
        baseUrl = "https://kuronime.sbs"
    }
}

dependencies {
    implementation(project(":lib:streamlareextractor"))
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:youruploadextractor"))
    implementation(project(":lib:unpacker"))
}
