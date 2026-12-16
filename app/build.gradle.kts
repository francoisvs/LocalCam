import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "za.home.localcam"
    compileSdk = 35

    defaultConfig {
        applicationId = "za.home.localcam"
        minSdk = 24
        targetSdk = 34
        versionCode = 15
        versionName = "1.4"
    }

    // Optional: sign with your own release key, also when pressing Run in Android Studio,
    // so Run can update an app that was installed from the published APK.
    // The key details are kept OUTSIDE the project, in ~/keys/keystore.properties:
    //   storeFile=/home/you/keys/localcam-release.jks
    //   storePassword=...
    //   keyAlias=localcam
    //   keyPassword=...
    val keyProps = File(System.getProperty("user.home"), "keys/keystore.properties")
    val ownKey = if (keyProps.exists()) {
        val p = Properties().apply { keyProps.inputStream().use { load(it) } }
        signingConfigs.create("own") {
            storeFile = file(p.getProperty("storeFile"))
            storePassword = p.getProperty("storePassword")
            keyAlias = p.getProperty("keyAlias")
            keyPassword = p.getProperty("keyPassword")
        }
    } else null

    buildTypes {
        release {
            isMinifyEnabled = false
            if (ownKey != null) signingConfig = ownKey
        }
        debug {
            if (ownKey != null) signingConfig = ownKey
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    // Grid tiles use ExoPlayer (Media3): a separate RTSP engine that can run several streams at once
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
}
