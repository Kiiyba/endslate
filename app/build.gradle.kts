plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.kiiyba.editor"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.kiiyba.editor"
        minSdk = 29
        targetSdk = 35
        versionCode = 18
        versionName = "0.9.1"
    }

    // A fixed signing key kept in the repo, so every build (here or on GitHub)
    // is signed the same way and new versions install over old ones.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.jks")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { t ->
            t.forkEvery = 1 // fresh simulator per test class, so leftover video players can't interfere
            // Optional Maven mirror for Robolectric's Android jars (used on rate-limited machines).
            System.getenv("MAVEN_MIRROR")?.let { t.systemProperty("robolectric.dependency.repo.url", it) }
        }
    }
}

dependencies {
    val media3 = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-transformer:$media3")
    implementation("androidx.media3:media3-effect:$media3")
    implementation("androidx.media3:media3-common:$media3")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")

    // Tests: run the UI on a simulated Android (Robolectric) on the build machine.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
