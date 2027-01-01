import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Single version source (DESIGN.md §11.1): repo-root version.properties.
val versionProps = Properties().apply {
    rootProject.file("../version.properties").inputStream().use { load(it) }
}
val pkshellVersionName: String = versionProps.getProperty("versionName")
    ?: error("version.properties: versionName missing")
val pkshellVersionCode: Int = versionProps.getProperty("versionCode")?.trim()?.toIntOrNull()
    ?: error("version.properties: versionCode missing or not an integer")

android {
    namespace = "com.neststudio.pocketshell"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.neststudio.pocketshell"
        minSdk = 26
        targetSdk = 35
        versionCode = pkshellVersionCode
        versionName = pkshellVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            // `-PtestApp=x`: a second app beside the installed one for device checks, with its own pairings.
            (findProperty("testApp") as String?)?.let { applicationIdSuffix = ".$it" }
        }
        release {
            // Update-in-place requires the same signing key as v0.1.0, which was signed with the default
            // debug keystore (~/.android/debug.keystore). Release reuses that signing config.
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = false
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(project(":terminal-view"))

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.webkit:webkit:1.12.1") // ProxyController: the web view goes through the PC
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // In-app video player: streams PC files with Range requests over the app's pinned OkHttp client.
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.5.1")
    implementation("io.noties.markwon:core:4.6.2") // .md previews in the file viewer
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") // share PIN as a QR code, and scanning it

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    // Real org.json for JVM unit tests (android.jar only has stubs).
    testImplementation("org.json:json:20240303")
}
