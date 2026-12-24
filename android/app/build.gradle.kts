import groovy.json.JsonOutput
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use(::load)
    }
}
val releaseBuildRequested = gradle.startParameter.taskNames.any {
    it.contains("release", ignoreCase = true)
}

if (releaseBuildRequested && !keystorePropertiesFile.exists()) {
    throw GradleException("android/keystore.properties is required for a signed release build")
}

android {
    namespace = "com.automatictools.app"
    compileSdk = 35

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.automatictools.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "1.1.8"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = rootProject.file(requireNotNull(keystoreProperties.getProperty("storeFile")))
                storePassword = requireNotNull(keystoreProperties.getProperty("storePassword"))
                keyAlias = requireNotNull(keystoreProperties.getProperty("keyAlias"))
                keyPassword = requireNotNull(keystoreProperties.getProperty("keyPassword"))
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
    }
}

dependencies {
    implementation("androidx.core:core:1.15.0")
}

// Keep the public update manifest next to the signed APK on both build platforms.
val releaseDirectory = layout.buildDirectory.dir("outputs/apk/release")
val releaseCode = requireNotNull(android.defaultConfig.versionCode)
val releaseName = requireNotNull(android.defaultConfig.versionName)
val releaseNotes = rootProject.file("release-notes/$releaseName.txt")
tasks.matching { it.name == "assembleRelease" }.configureEach {
    doLast {
        val directory = releaseDirectory.get().asFile
        val apk = directory.resolve("app-release.apk")
        val sha256 = MessageDigest.getInstance("SHA-256").digest(apk.readBytes())
            .joinToString("") { "%02x".format(it) }
        val metadata = mapOf(
            "versionCode" to releaseCode,
            "versionName" to releaseName,
            "notes" to if (releaseNotes.isFile) releaseNotes.readText().trim() else "",
            "size" to apk.length(),
            "sha256" to sha256,
        )
        directory.resolve("android-update.json").writeText(JsonOutput.toJson(metadata))
    }
}
