plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.dysync"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.dysync"
        minSdk = 24
        targetSdk = 35
        versionCode = 5
        versionName = "2.0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    // 签名密钥只从环境变量读取，不在仓库里写死密码。
    // 没有密钥文件时 release 回退到 debug 签名，保证本地能构建；
    // CI 应通过 Secrets 注入固定密钥，否则每次构建签名不同、无法覆盖升级。
    val ciKeystorePath = System.getenv("CI_KEYSTORE_PATH") ?: "ci-release.keystore"
    val ciKeystoreFile = file(ciKeystorePath)
    signingConfigs {
        create("ciRelease") {
            storeFile = ciKeystoreFile
            storePassword = System.getenv("CI_KEYSTORE_PASSWORD") ?: ""
            keyAlias = System.getenv("CI_KEY_ALIAS") ?: "dysync"
            keyPassword = System.getenv("CI_KEY_PASSWORD") ?: ""
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (ciKeystoreFile.exists()) {
                signingConfigs.getByName("ciRelease")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            isDebuggable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.fragment:fragment-ktx:1.8.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    // WebView ProxyController（官方代理 API）
    implementation("androidx.webkit:webkit:1.11.0")

    // 原生播放器：Media3 ExoPlayer + ViewPager2 竖屏信息流
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.4.1")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil:2.7.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}