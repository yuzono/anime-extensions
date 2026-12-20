plugins {
    alias(kei.plugins.multisrc)
}

yuzono {
    baseVersionCode = 9
    libVersion = "16"

    deeplink {
        path("/..*")
    }
}
