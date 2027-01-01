plugins {
    id("com.android.application")
    id("dev.flutter.flutter-gradle-plugin")
}

android {
    namespace = "local.anyapk"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = flutter.ndkVersion

    val anyapkApplicationId = project.findProperty("anyapkApplicationId")?.toString()
        ?: "local.anyapk"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = anyapkApplicationId
        minSdk = 26
        targetSdk = flutter.targetSdkVersion
        versionCode = flutter.versionCode
        versionName = flutter.versionName
        val appVersion = rootProject.file("../pubspec.yaml").readLines()
            .first { it.startsWith("version:") }.substringAfter(':').trim()
        buildConfigField("String", "APP_VERSION", "\"$appVersion\"")
        buildConfigField("long", "BUILD_TIME", "${System.currentTimeMillis()}L")
        ndk {
            abiFilters.clear()
            abiFilters.add("arm64-v8a")
        }
    }

    val keyFile = rootProject.file("../.local/release.p12")
    if (keyFile.exists()) {
        signingConfigs.create("release") {
            storeFile = keyFile
            storePassword = keyFile.resolveSibling("sign.pass").readText().trim()
            keyAlias = "anyapk"
            keyPassword = storePassword
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
}

flutter {
    source = "../.."
}

dependencies {
    implementation(files("libs/hev-socks5-tunnel.aar"))
}
