import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing is optional: without keystore.properties (a fresh clone) debug builds and unit
// tests still work and assembleRelease produces an unsigned APK. It never falls back to the debug key.
val keystoreProperties = rootProject.file("keystore.properties").takeIf { it.isFile }?.let { file ->
    Properties().apply { load(file.readText().removePrefix("\uFEFF").reader()) }
}

android {
    namespace = "io.github.hyperpill"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.hyperpill"
        minSdk = 33
        targetSdk = 35
        versionCode = 42
        versionName = "3.3.0"
    }

    buildFeatures { buildConfig = true }

    signingConfigs {
        keystoreProperties?.let { props ->
            fun required(key: String) = requireNotNull(props.getProperty(key)?.takeIf(String::isNotBlank)) {
                "keystore.properties is missing '$key'"
            }
            create("release") {
                storeFile = rootProject.file(required("storeFile"))
                storePassword = required("storePassword")
                keyAlias = required("keyAlias")
                keyPassword = required("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
    implementation("androidx.dynamicanimation:dynamicanimation:1.0.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    testImplementation("junit:junit:4.13.2")
}
