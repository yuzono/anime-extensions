import com.google.devtools.ksp.gradle.KspAATask
import io.github.keiyoushi.gradle.api.ContentWarning
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "DuckStreams"
    versionCode = 43
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    torrent = true

    source {
        lang = "all"
        baseUrl = "https://duck-tools.pages.dev"
    }
}

val testDir = rootProject.file("test").relativeTo(projectDir).path

android {
    sourceSets {
        named("test") {
            java.directories.add(testDir)
            kotlin.directories.add(testDir)
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("org.apache.commons:commons-text:1.15.0")

    testImplementation(libs.bundles.common)
    testImplementation(project(":extensions-lib"))
    testImplementation(libs.androidx.preference)
    testImplementation(libs.junit)
}

val compileTestEpisodeStub = tasks.register<JavaCompile>("compileTestEpisodeStub") {
    source(fileTree("test-stub"))
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("intermediates/test-stub-classes"))
    sourceCompatibility = JavaVersion.VERSION_11.toString()
    targetCompatibility = JavaVersion.VERSION_11.toString()
    options.release.set(11)
}

afterEvaluate {
    tasks.withType<KspAATask>().configureEach {
        if (name.endsWith("UnitTestKotlin")) {
            // ExtensionPlugin configures kei_sources for @Source generation on main compilations;
            // unit tests declare no @Source class, so clear kei_sources to avoid a spurious KSP error.
            kspConfig.apOptions.set(emptyMap())
            kspConfig.processorOptions.set(emptyMap())
        }
    }

    val compileDebugMain = tasks.named<KotlinJvmCompile>("compileDebugKotlin")
    tasks.withType<KotlinJvmCompile>().configureEach {
        if (name == "compileDebugUnitTestKotlin") {
            dependsOn(compileDebugMain)
            val mainClasses = compileDebugMain.flatMap { it.destinationDirectory }
            val priorLibraries = libraries.from.toTypedArray()
            libraries.setFrom(mainClasses, *priorLibraries)
            val priorFriends = friendPaths.from.toTypedArray()
            friendPaths.setFrom(mainClasses, *priorFriends)
        }
    }

    tasks.withType<Test>().configureEach {
        dependsOn(compileTestEpisodeStub)
        classpath = files(compileTestEpisodeStub.flatMap { it.destinationDirectory }) + classpath
    }
}
