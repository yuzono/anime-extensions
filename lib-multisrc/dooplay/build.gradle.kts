plugins {
    alias(kei.plugins.multisrc)
}

yuzono {
    baseVersionCode = 6
    libVersion = "16"

    deeplink {
        path("/.*/..*")
    }
}
