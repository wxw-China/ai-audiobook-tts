plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ai.audiobook"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ai.audiobook"
        minSdk = 24
        targetSdk = 34
        versionCode = 16
        versionName = "0.6.4"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    // lite=精简版（不含内置模型，更新体积小，首次使用在设置中心下载模型）
    // full=完整版（内置模型，装上即用）
    flavorDimensions += "edition"
    productFlavors {
        create("lite") { dimension = "edition" }
        create("full") { dimension = "edition" }
    }

    // 按 ABI 拆分 APK：单架构包显著减小（如仅 arm64）
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    buildFeatures { buildConfig = true }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        // 模型文件不二次压缩，加快打包与首帧加载
        aaptOptions { noCompress += listOf("onnx", "bin", "fst") }
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.apache.commons:commons-compress:1.26.0")

    // sherpa-onnx 官方 AAR（本地 libs，含 jniLibs 与 Kotlin API）
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))

    testImplementation("junit:junit:4.13.2")
}
