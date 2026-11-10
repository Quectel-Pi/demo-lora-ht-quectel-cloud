plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.quectel.cloudviewer"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.quectel.cloudviewer"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        multiDexEnabled = true
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
}

dependencies {
    // 移远 Android IoT SDK（本地 AAR）
    implementation(fileTree("libs") { include("*.aar") })

    // Readme 里要求的远程依赖
    implementation("com.google.code.gson:gson:2.9.1")
    implementation("com.kyleduo.switchbutton:library:2.1.0")
    implementation("com.airbnb.android:lottie:6.0.0")
    implementation("com.github.CymChad:BaseRecyclerViewAdapterHelper:3.0.8")
    implementation("org.greenrobot:eventbus:3.3.1")
    implementation("com.squareup.okhttp3:okhttp:4.10.0")
    implementation("com.guolindev.permissionx:permissionx:1.6.4")
    implementation("com.github.bumptech.glide:glide:4.11.0")
    implementation("com.tencent:mmkv:1.2.14")
    implementation("com.tencent.mars:mars-xlog:1.2.6")
    implementation("com.github.hufeiyang.Android-AppLifecycleMgr:applifecycle-api:1.0.4")

    // Compose
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    // SDK 的 BLE 模块依赖（Readme 未列出，但 QuecBleServiceManager 需要）
    implementation("com.polidea.rxandroidble2:rxandroidble:1.18.1")
    implementation("io.reactivex.rxjava2:rxjava:2.2.21")
    implementation("io.reactivex.rxjava2:rxandroid:2.1.1")
    implementation("androidx.multidex:multidex:2.0.1")
}
