plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mproxy.bridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mproxy.bridge"
        minSdk = 23
        targetSdk = 34
        versionCode = 8
        versionName = "1.1.6"
    }

    signingConfigs {
        create("release") {
            val localKeystore = file("mproxy-release.jks")
            val fallbackKeystore = file("/mnt/depo/Arşiv/Projeler/M-Portal/M-Proxy VPN/m-proxy-android/mproxy-release.jks")
            storeFile = if (localKeystore.exists()) localKeystore else fallbackKeystore
            storePassword = "mproxy2024secure"
            keyAlias = "mproxy-key"
            keyPassword = "mproxy2024secure"
        }
    }

    buildTypes {
        debug {
            // Enable shrinking & minification for debug too → much smaller APK
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                file("proguard-rules.pro")
            )
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                file("proguard-rules.pro")
            )
        }
    }

    // Build both arm64-v8a (modern 64-bit) and armeabi-v7a (older/low-end 32-bit devices)
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    // Strip unnecessary files from dependencies (saves ~1-2MB)
    packaging {
        resources {
            excludes += listOf(
                "META-INF/*.kotlin_module",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/*.SF",
                "META-INF/*.DSA",
                "META-INF/*.RSA",
                "kotlin/**",
                "**.properties",
                "DebugProbesKt.bin",
            )
        }
        jniLibs {
            // Keep arm64-v8a and armeabi-v7a native libs; exclude x86/x86_64 emulator-only libs
            excludes += listOf(
                "lib/x86/**",
                "lib/x86_64/**",
            )
            // Compress .so files in APK → reduces APK size
            // (Installed size on device remains the same)
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
        // Remove debug information from Kotlin compilation
        freeCompilerArgs += listOf("-Xno-call-assertions", "-Xno-receiver-assertions", "-Xno-param-assertions")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")

    // sing-box libbox (aar/jar under libs/)
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))
}
