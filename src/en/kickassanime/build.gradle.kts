import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "KickAssAnime"
    versionCode = 67
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        // Check domains here: https://kickassanime.cx/
        // Main site. Other domains are redirects to this site, meaning that any search with these domains fail because of non-existant addresses.
        baseUrl {
            mirrors(
                "https://kaa.al",
                // Removed https://kaa.lt and https://kaa.to as they redirect to kaa.al
                // Removed https://kaa.si as its certificate expired, leading to SSL errors
                // Removed https://kaa.rs, https://kickass-anime.ro and https://kickass-anime.ru as their domains expired
            )
        }
    }

    deeplink {
        host("kaa.al")
        host("kaa.lt")
        host("kaa.to")
        path("/..*")
    }
}

dependencies {
    implementation(project(":lib:cryptoaes"))
    implementation(project(":lib:playlistutils"))
}
