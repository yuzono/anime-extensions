plugins {
    alias(kei.plugins.multisrc)
}

yuzono {
    baseVersionCode = 8
    libVersion = "16"

    deeplink {
        path("/..*")
    }
}
