import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.paw.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.anthonyalves.nosstudio"
        minSdk = 31
        targetSdk = 36
        versionCode = 26
        versionName = "0.16.1"

        // arm64-v8a only; widen before a wider release.
        ndk { abiFilters += if (providers.gradleProperty("kitEmulator").isPresent) "x86_64" else "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        externalNativeBuild {
            // Oboe's prefab AAR links against the shared STL.
            cmake { arguments += "-DANDROID_STL=c++_shared" }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.5"
        }
    }

    // Release signing reads keystore.properties in the project root (storeFile,
    // storePassword, keyAlias, keyPassword). Without it release stays unsigned.
    val keystoreProps = rootProject.file("keystore.properties")
    if (keystoreProps.exists()) {
        val props = Properties().apply { keystoreProps.inputStream().use { load(it) } }
        signingConfigs.create("release") {
            storeFile = file(props.getProperty("storeFile"))
            storePassword = props.getProperty("storePassword")
            keyAlias = props.getProperty("keyAlias")
            keyPassword = props.getProperty("keyPassword")
        }
    }

    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
        prefab = true
    }

    testOptions {
        unitTests {
            // Robolectric renders the real screens on the JVM (tools/snapshots.sh).
            // Roborazzi always records, so a run regenerates the PNGs.
            isIncludeAndroidResources = true
            all {
                it.systemProperty("robolectric.graphicsMode", "NATIVE")
                it.systemProperty("robolectric.dependency.repo.url",
                    if (providers.gradleProperty("retryRobolectric").isPresent)
                        "https://maven-central.storage-download.googleapis.com/maven2"
                    else "https://repo.maven.apache.org/maven2")
                it.systemProperty("roborazzi.test.record", "true")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")
    implementation("me.zhanghai.android.libarchive:library:1.1.6")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("com.google.oboe:oboe:1.10.0")

    // JVM screen snapshots (app/src/test/kotlin/org/paw/app/snap/).
    testImplementation(platform("androidx.compose:compose-bom:2026.06.01"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.15.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.43.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.43.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.compose.ui:ui-test-manifest")
}
