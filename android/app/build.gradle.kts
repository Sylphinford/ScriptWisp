import java.io.File
import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 本地签名配置：android/keystore.properties（已 gitignore，不入库）
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        FileInputStream(keystorePropsFile).use { load(it) }
    }
}
val hasReleaseKeystore = keystorePropsFile.exists()

android {
    namespace = "io.github.sylphinford.scriptwisp"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.sylphinford.scriptwisp"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.3.1"
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                val rawPath = keystoreProps.getProperty("storeFile") ?: ""
                storeFile = File(rawPath).let { if (it.isAbsolute) it else rootProject.file(rawPath) }
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

// 契约是单一事实来源：构建时把 contract/capabilities.json 同步进 assets，供调试端口 /capabilities 返回
val syncContract by tasks.registering(Copy::class) {
    from(rootProject.file("../contract/capabilities.json"))
    into(layout.projectDirectory.dir("src/main/assets"))
}
tasks.configureEach {
    val readsAssets = (name.startsWith("merge") && name.endsWith("Assets")) ||
        (name.startsWith("generate") && name.contains("Lint")) ||
        name.startsWith("lintVital") ||
        name.startsWith("lintRelease")
    if (readsAssets) {
        dependsOn(syncContract)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
}
