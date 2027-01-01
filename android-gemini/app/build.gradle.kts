import org.jetbrains.kotlin.gradle.dsl.JvmTarget
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "app.displaystream.gemini"
    compileSdk = 36
    defaultConfig {
        applicationId = "app.displaystream.gemini"
        minSdk = 31
        targetSdk = 36
        versionCode = 2
        versionName = "0.2"
        // Meta credentials. With no project set, "0" = Developer Mode (personal use on your own glasses).
        // CI fills these from the MWDAT_APP_ID / MWDAT_CLIENT_TOKEN secrets (Wearables Developer Center
        // project, needed for "Hey Meta, start Gemini"). Never commit the client token: this repo is public.
        manifestPlaceholders["mwdat_application_id"] = System.getenv("MWDAT_APP_ID")?.trim()?.takeIf { it.isNotEmpty() } ?: "0"
        manifestPlaceholders["mwdat_client_token"] = System.getenv("MWDAT_CLIENT_TOKEN")?.trim()?.takeIf { it.isNotEmpty() } ?: "0"
    }
    // A fixed debug key, so each new build installs over the last one (no uninstall, settings kept).
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}
kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }
dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.meta.wearable:mwdat-core:1.0.1")
    implementation("com.meta.wearable:mwdat-camera:1.0.1")
    implementation("com.meta.wearable:mwdat-display:1.0.1")
    implementation("com.meta.wearable:mwdat-speech:1.0.1")
    implementation("com.google.android.gms:play-services-home:17.12.0")
    implementation("com.google.android.gms:play-services-home-types:17.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // Android's own isn't there in unit tests
}
