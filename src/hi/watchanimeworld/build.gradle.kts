import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "WatchAnimeWorld"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "animestream"

    source {
        lang = "hi"
        baseUrl = "https://watchanimeworld.ro"
    }
}

dependencies {
    implementation(project(":lib:abyssextractor"))
    implementation(project(":lib:episodemetadatafetcher"))
    implementation(project(":lib:playlistutils"))
}
