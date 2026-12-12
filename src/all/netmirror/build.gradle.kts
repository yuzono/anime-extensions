import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "NetMirror"
    versionCode = 2
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    // Keep in step with PLATFORMS in NetMirror.kt. The path makes "Open in WebView" land on the site's
    // landing page, from which its home page shows the check that sets the session cookie
    listOf("Netflix", "Prime Video", "Hotstar", "Disney", "Marvel", "Star Wars", "Pixar").forEach {
        source {
            name = it
            lang = "all"
            baseUrl = "https://net89.cc/mobile"
        }
    }
}

dependencies {
    implementation(project(":lib:cloudflareinterceptor"))
    implementation(project(":lib:playlistutils"))
}
