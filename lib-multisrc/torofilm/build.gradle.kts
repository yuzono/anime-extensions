plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    api(project(":lib:abyssextractor"))
    api(project(":lib:filemoonextractor"))
    api(project(":lib:fireplayerextractor"))
    api(project(":lib:playlistutils"))
    api(project(":lib:vidmolyextractor"))
}

yuzono {
    baseVersionCode = 1
    libVersion = "16"

    deeplink {
        path("/series/..*")
        path("/movies/..*")
        path("/episode/..*")
    }
}
