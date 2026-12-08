import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Per-site builds: ./gradlew assembleDebug -PstartUrl=https://example.com -PappName="Example" -PappId=dev.streamwhatever.example
val startUrl = (project.findProperty("startUrl") as String?) ?: ""
val appName = (project.findProperty("appName") as String?) ?: "stream-whatever"
val appId = (project.findProperty("appId") as String?) ?: "dev.streamwhatever.app"

// The GitHub repository (owner/name) whose releases the app offers as updates; blank turns the
// updater off. An app with its own id cannot be updated by this repository's APK, so it gets none
// unless one is named: -PupdateRepo=owner/name
val updateRepo = (project.findProperty("updateRepo") as String?)
    ?: if (appId == "dev.streamwhatever.app") "therealbenstein/stream-whatever" else ""

// Release builds: ./gradlew assembleRelease -PversionName=1.2.0 -PversionCode=12
val appVersionName = (project.findProperty("versionName") as String?) ?: "1.0"
val appVersionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1

// Release signing. Nothing about the key lives in the repo: each value comes from an environment
// variable (CI secrets) or, for local release builds, a property in ~/.gradle/gradle.properties.
// Without them assembleRelease still runs but produces an unsigned APK, which cannot be installed.
fun signingValue(env: String, property: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() } ?: (project.findProperty(property) as String?)?.takeIf { it.isNotBlank() }

val releaseKeystoreFile = signingValue("RELEASE_KEYSTORE_FILE", "releaseKeystoreFile")
val releaseKeystorePassword = signingValue("RELEASE_KEYSTORE_PASSWORD", "releaseKeystorePassword")
val releaseKeyAlias = signingValue("RELEASE_KEY_ALIAS", "releaseKeyAlias")
val releaseKeyPassword = signingValue("RELEASE_KEY_PASSWORD", "releaseKeyPassword") ?: releaseKeystorePassword
val canSignRelease = releaseKeystoreFile != null && releaseKeystorePassword != null && releaseKeyAlias != null

android {
    namespace = "dev.streamwhatever.app"
    compileSdk = 35

    defaultConfig {
        applicationId = appId
        minSdk = 22          // Fire OS 5
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "START_URL", "\"$startUrl\"")
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
        resValue("string", "app_name", appName)
    }

    signingConfigs {
        if (canSignRelease) {
            create("release") {
                storeFile = file(releaseKeystoreFile!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            // No code shrinking: the app has no dependencies and is under 1 MB as it is.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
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
