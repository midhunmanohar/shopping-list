import java.util.Properties

plugins {
    id("com.android.application")
    id("com.google.gms.google-services")
}

// Release signing — keystore.properties lives OUTSIDE version control (this
// project isn't a git repo, but keep the file private anyway, chmod 600).
// Format:
//   release.storeFile=/abs/path/to/keystore.jks
//   release.storePassword=...
//   release.keyAlias=...
//   release.keyPassword=...
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.midhun.shoppinglist"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.midhun.shoppinglist"
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "1.8"

        // 2026-12-20 (v1.4): Gemini key baked into BuildConfig. Read from the
        // untracked .gemini-key in the project root (copied from the OpenWA
        // key, not committed — see .gitignore).
        val geminiKeyFile = rootProject.file(".gemini-key")
        val geminiKey = if (geminiKeyFile.exists()) geminiKeyFile.readText().trim() else ""
        buildConfigField("String", "GEMINI_API_KEY", "\"$geminiKey\"")
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("release.storeFile"))
                storePassword = keystoreProps.getProperty("release.storePassword")
                keyAlias = keystoreProps.getProperty("release.keyAlias")
                keyPassword = keystoreProps.getProperty("release.keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (keystorePropsFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                // Never silently ship a debug-signed release — fail loudly.
                throw GradleException(
                    "keystore.properties not found — refusing to build a " +
                    "debug-signed release. Create it (see comments at top)."
                )
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // Firebase — BoM pins all module versions (Firestore + Auth).
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-messaging")
    implementation("com.google.android.gms:play-services-auth")
    // Credential Manager + Google ID helper (modern sign-in surface).
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
}
