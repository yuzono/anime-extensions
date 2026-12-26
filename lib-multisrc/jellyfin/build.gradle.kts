plugins {
    alias(kei.plugins.multisrc)
}

yuzono {
    baseVersionCode = 1
    libVersion = "16"
}

dependencies {
    implementation("org.apache.commons:commons-text:1.15.0")
}
