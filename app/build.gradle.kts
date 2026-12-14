import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
}

base {
    archivesName = "exifix"
}

android {
    namespace = "com.example.exifix"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.exifix"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    // Release key from the environment (set by CI, see README "Building on GitHub").
    // Without it, release builds are signed with the local debug key so the APK still installs.
    val releaseKeystore = providers.environmentVariable("EXIFIX_KEYSTORE").orNull
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = providers.environmentVariable("EXIFIX_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("EXIFIX_KEY_ALIAS").getOrElse("exifix")
                keyPassword = storePassword // PKCS12 keystores use one password for store and key
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName(if (releaseKeystore != null) "release" else "debug")
        }
    }
    buildFeatures {
        // BuildConfig.DEBUG gates the fault-injection hooks used to test crash recovery
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/*.version"
            excludes += "/kotlin/**"
            excludes += "DebugProbesKt.bin"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.exifinterface)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
