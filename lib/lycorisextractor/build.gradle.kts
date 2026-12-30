plugins {
    alias(kei.plugins.library)
}

dependencies {
    implementation(project(":lib:rumbleextractor"))
    compileOnlyApi("com.squareup.okhttp3:okhttp-brotli:5.3.2")
}
