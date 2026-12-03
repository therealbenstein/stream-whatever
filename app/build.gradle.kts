import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Per-site builds: ./gradlew assembleDebug -PstartUrl=https://example.com -PappName="Example" -PappId=dev.streamwhatever.example
val startUrl = (project.findProperty("startUrl") as String?) ?: ""
val appName = (project.findProperty("appName") as String?) ?: "stream-whatever"
val appId = (project.findProperty("appId") as String?) ?: "dev.streamwhatever.app"

android {
    namespace = "dev.streamwhatever.app"
    compileSdk = 35

    defaultConfig {
        applicationId = appId
        minSdk = 22          // Fire OS 5
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "START_URL", "\"$startUrl\"")
        resValue("string", "app_name", appName)
    }

    buildFeatures {
        buildConfig = true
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
