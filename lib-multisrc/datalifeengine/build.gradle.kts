plugins {
    alias(kei.plugins.multisrc)
}

yuzono {
    baseVersionCode = 3
    libVersion = "16"
}

dependencies {
    api(project(":lib:playlistutils"))
}
