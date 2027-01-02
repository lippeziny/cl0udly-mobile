plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// the version lives in version.txt: release-please bumps it in the release PR, the APK and the app read it here
val appVersion = rootProject.file("version.txt").readText().trim()
val versionBits = appVersion.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }

android {
    namespace = "app.ocmobile"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.ocmobile"
        minSdk = 26
        // 28 on purpose: proot runs binaries from the app data directory,
        // and with targetSdk >= 29 Android forbids exec from app_data_file (same as Termux).
        // The APK is distributed as a file, not through Play.
        targetSdk = 28

        // above the old hand-picked codes (24 and lower) and rising with the version: 0.0.6 -> 100006
        versionCode = 100_000 + versionBits.getOrElse(0) { 0 } * 10_000 + versionBits.getOrElse(1) { 0 } * 100 + versionBits.getOrElse(2) { 0 }
        versionName = appVersion
        // -Pabi=armeabi-v7a: a build for 32-bit phones without proot, it only connects to a computer
        ndk { abiFilters += (findProperty("abi") as String? ?: "arm64-v8a") }
        buildConfigField("boolean", "DEMO", "false")
    }

    // targetSdk 28: see above; not an error for an APK outside Play
    lint { disable += "ExpiredTargetSdkVersion" }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // No own key yet: sign with the debug key so the APK installs on the phone.
            signingConfig = signingConfigs.getByName("debug")
        }
        // Ad build: installs next to the real app, filled with demo chats and memory, talks to promo-almost/demo-server
        create("demo") {
            initWith(getByName("release"))
            applicationIdSuffix = ".demo"
            // run-as works: the recording script puts drafts and settings straight into its prefs
            isDebuggable = true
            matchingFallbacks += "release"
            buildConfigField("boolean", "DEMO", "true")
        }
    }

    buildFeatures { compose = true; buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        // proot and its libraries ship as lib*.so and must be extracted to disk,
        // otherwise they can't be run as executables.
        jniLibs.useLegacyPackaging = true
        jniLibs.keepDebugSymbols += "**/*.so"
        resources.excludes += listOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // the screen shots tests (Robolectric) draw with the app's own fonts and pictures
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.coil.compose)
    implementation(libs.coil.network)
    implementation(libs.coil.svg)
    implementation(libs.gms.code.scanner)
    implementation(libs.zxing.core)
    implementation(libs.androidx.fragment)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    testImplementation(libs.junit)
    // pictures of screens without a phone: build/shots (TopBarShotsTest)
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation(platform(libs.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
