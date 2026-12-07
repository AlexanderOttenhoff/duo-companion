import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI passes the run number so every build is an update Obtainium can see
val buildNumber = (System.getenv("BUILD_NUMBER") ?: "1").toInt()

// Release signing without a key in git: CI decodes the keystore from the RELEASE_KEYSTORE_BASE64 secret and passes
// RELEASE_KEYSTORE_PASSWORD / RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD; a local build reads the same four from a
// git-ignored keystore.properties (storeFile, storePassword, keyAlias, keyPassword). Neither: the release build is
// debug-signed, so it still builds (tools/make-release-key.sh makes the key and sets the secrets).
val keyProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
fun key(prop: String, env: String): String? = System.getenv(env) ?: keyProps.getProperty(prop)
val storePath = key("storeFile", "RELEASE_KEYSTORE_FILE")

android {
    namespace = "net.ottenhoff.duocompanion"
    compileSdk = 35

    defaultConfig {
        applicationId = "net.ottenhoff.duocompanion"
        minSdk = 29
        targetSdk = 35
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
    }

    signingConfigs {
        if (storePath != null) create("release") {
            storeFile = rootProject.file(storePath)
            storePassword = key("storePassword", "RELEASE_KEYSTORE_PASSWORD")
            keyAlias = key("keyAlias", "RELEASE_KEY_ALIAS")
            keyPassword = key("keyPassword", "RELEASE_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // QR scanning through Google Play services: no camera permission here (owner's PoC choice, 2026-12-07)
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
