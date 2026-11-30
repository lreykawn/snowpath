plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.w09.linux"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.w09.linux"
        minSdk = 26
        targetSdk = 34
        versionCode = 37
        versionName = "0.7.0"
        resourceConfigurations += listOf("zh", "en")
    }

    buildTypes {
        release {
            // 装机 App 要读块设备，混淆省不下多少，出问题反而难查
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.12.0")
    // 纯 Java 的 xz 解码：鸿蒙没有 xz 二进制，而镜像用 xz 压能比 gzip 小三分之一。
    // 100 KB 换「不用把 3 GB 的裸镜像塞进手机」，值。
    implementation("org.tukaani:xz:1.10")
}
