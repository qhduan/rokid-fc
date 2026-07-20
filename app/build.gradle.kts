plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.risenav.rokid.fc"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.risenav.rokid.fc"
        minSdk = 28
        targetSdk = 36
        versionCode = 1000
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            storeFile = file("../rokid-fc.keystore")
            storePassword = "rokid123"
            keyAlias = "rokid-fc"
            keyPassword = "rokid123"
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    // 本地 AAR 里的 .so 已按 ABI 打包，无需额外 strip
    packagingOptions {
        jniLibs.useLegacyPackaging = false
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    // NES 模拟器内核（本地 AAR，含 libnes.so）
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))
}
