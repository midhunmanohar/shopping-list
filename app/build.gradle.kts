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

// 2026-12-24: QuickCommerceAPI key (BlinkIt/Zepto/BigBasket pricing).
// Untracked .qca-key in the project root, same pattern as .gemini-key.
// Hoisted out of defaultConfig because each productFlavor references it.
val qcaKeyFile = rootProject.file(".qca-key")
val qcaKey = if (qcaKeyFile.exists()) qcaKeyFile.readText().trim() else ""

android {
    namespace = "com.midhun.shoppinglist"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.midhun.shoppinglist"
        minSdk = 26
        targetSdk = 35
        versionCode = 12
        versionName = "1.9.1"

        // 2026-12-20 (v1.4): Gemini key baked into BuildConfig. Read from the
        // untracked .gemini-key in the project root (copied from the OpenWA
        // key, not committed — see .gitignore).
        val geminiKeyFile = rootProject.file(".gemini-key")
        val geminiKey = if (geminiKeyFile.exists()) geminiKeyFile.readText().trim() else ""
        buildConfigField("String", "GEMINI_API_KEY", "\"$geminiKey\"")

        // 2026-12-24: QuickCommerceAPI key — set per-flavor below
        // (prod empty, staging real key).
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

    // ---------------------------------------------------------------------
    // Staging variant (2026-12-24): a SECOND installable app that shares the
    // codebase and the Firebase project but has its own applicationId, so it
    // sits on Midhun's phone beside the release build and can never update or
    // overwrite the version on his wife's phone.
    //
    //   ./gradlew assembleStaging        -> app-staging.apk  (suffix .staging)
    //   ./gradlew assembleRelease        -> ShoppingList.apk (the shipped one)
    //
    // Staging is debug-signed (its own key, auto-generated) and gets a
    // distinct label "Shopping List (staging)" so the two are tellable apart
    // in the launcher. It is NOT pointed at a separate Firestore household —
    // it still needs its own household (create one in the app, or join),
    // which is the isolation that matters: staging items never appear in the
    // wife's household, and her FCM token is untouched.
    // ---------------------------------------------------------------------
    flavorDimensions += "tier"
    productFlavors {
        create("prod") {
            dimension = "tier"
            resValue("string", "app_name", "Shopping List")
            // 2026-12-24 (v1.9): the price chips ship to prod. Same key as
            // staging — the two apps share the QuickCommerceAPI account.
            buildConfigField("String", "QCA_API_KEY", "\"$qcaKey\"")
            // Staging isolation is OFF for prod: IS_STAGING gates the
            // household guard (findMyHousehold / joinByCode / new-household
            // name), none of which must apply to the real app.
            buildConfigField("boolean", "IS_STAGING", "false")
        }
        create("staging") {
            dimension = "tier"
            applicationIdSuffix = ".staging"
            versionNameSuffix = "-staging"
            // Its own debug/release signing so it can never be confused with
            // (or update) the shipped app.
            signingConfig = signingConfigs.getByName("debug")
            resValue("string", "app_name", "Shopping List (staging)")
            // staging gets the real pricing key; prod stays empty (see above).
            buildConfigField("String", "QCA_API_KEY", "\"$qcaKey\"")
            // 2026-12-24: staging must NEVER share a household with the
            // release app — see HouseholdStore.findMyHousehold()'s IS_STAGING
            // guard and GateActivity.createHousehold(). This flag is what
            // makes the staging build refuse to touch the real household.
            buildConfigField("boolean", "IS_STAGING", "true")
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
