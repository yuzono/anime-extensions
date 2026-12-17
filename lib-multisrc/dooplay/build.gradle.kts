plugins {
    alias(kei.plugins.multisrc)
}

yuzono {
    baseVersionCode = 4
    libVersion = "16"

    deeplink {
        path("/.*/..*")
    }
}
