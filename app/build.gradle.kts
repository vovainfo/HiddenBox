plugins {
    id("com.android.application") version "9.1.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
}

android {
    namespace = "dev.hiddenbox"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.hiddenbox.prototype"
        minSdk = 26
        targetSdk = 36
        versionCode = 7
        versionName = "1.0-beta4"
        testInstrumentationRunner = "dev.hiddenbox.PlaybackProbe"
    }
    buildTypes {
        debug {
            // Switching launcher components can remove pinned home icons. Isolate the device test.
            if (providers.gradleProperty("launcherProbe").orNull == "true") applicationIdSuffix = ".launcherprobe"
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.01.00"))
    implementation("androidx.activity:activity-compose:1.12.3")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.media3:media3-exoplayer:1.9.2")
    implementation("androidx.media3:media3-ui:1.9.2")
    implementation("com.google.crypto.tink:tink-android:1.24.0")
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("com.lambdapioneer.argon2kt:argon2kt:1.6.0")
    testImplementation("junit:junit:4.13.2")
}
