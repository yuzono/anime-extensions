plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    api(project(":lib:playlistutils"))
}

yuzono {
    baseVersionCode = 10
    libVersion = "16"
}
