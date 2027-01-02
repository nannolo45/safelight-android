plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.spektracam"
    buildFeatures { buildConfig = true }
    compileSdk = 35

    defaultConfig {
        ndk { abiFilters += "arm64-v8a" } // phone is arm64; drops ~23 MB of ML Kit libs for other ABIs
        applicationId = "dev.spektracam"
        minSdk = 30
        targetSdk = 35
        versionCode = 300
        versionName = "1.5.214"
    }

    // One permanent key for every build, whichever machine builds it, so a new version always
    // installs over the old one (and keeps its looks and settings). Personal sideloaded app:
    // the key lives in the repo on purpose.
    signingConfigs {
        create("stable") {
            storeFile = file("spektracam.jks")
            storePassword = "spektracam"
            keyAlias = "spektracam"
            keyPassword = "spektracam"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("stable")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("stable")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources { excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES") } }
    androidResources { noCompress += "cube" }
    // Robolectric screen smoke tests (1.2.4) need the merged resources.
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Robolectric downloads its Android runtime; repo.maven.apache.org is the same Maven Central as its default host.
        unitTests.all { it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2") }
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.mlkit:face-detection:16.1.7")
    // 1.5.149: QR codes (Apache 2.0).
    implementation("com.google.zxing:core:3.5.3")
    // 1.5.214: the NAS folder shared with computers (SMB 2/3, Apache 2.0).
    implementation("com.hierynomus:smbj:0.14.0")
    // 1.5.35: OPPO CameraUnit SDK (Apache 2.0, from OPPO's OpenCapability Maven), to reach the other lenses.
    implementation(files("libs/camera-1.1.0.aar", "libs/base-1.0.13.aar"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.11.1")
    testImplementation("androidx.test:core:1.5.0")
}
