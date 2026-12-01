import java.io.FileInputStream
import java.util.Properties
import java.util.Base64
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    FileInputStream(keystorePropertiesFile).use { keystoreProperties.load(it) }
}

val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
// TC2 adaptive 3/4/5 closed-H1-bar STOP management; monotonic debug
// version preserves in-place upgrades from 4.64.57 on Demo phones.
val resolvedVersionCode = maxOf(46472, ciRunNumber ?: 46472)
val sourceRevision = System.getenv("GITHUB_SHA")
    ?.takeIf { Regex("[0-9a-f]{40}").matches(it) } ?: "LOCAL_UNSTAMPED"
val cockpitPreview = providers.gradleProperty("williamsCockpitPreview").orNull == "true"

val debugKeystoreFile = rootProject.file("build/williams-debug.p12")
val debugKeystorePassword = System.getenv("WILLIAMS_DEBUG_KEYSTORE_PASSWORD")
val debugKeystoreBase64 = System.getenv("WILLIAMS_DEBUG_KEYSTORE_B64")

if (!debugKeystoreBase64.isNullOrBlank() && !debugKeystorePassword.isNullOrBlank()) {
    debugKeystoreFile.parentFile.mkdirs()
    if (!debugKeystoreFile.exists()) {
        Base64.getDecoder().decode(debugKeystoreBase64).let {
            debugKeystoreFile.writeBytes(it)
        }
    }
}

android {
    namespace = "com.williamsbot"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.williamsbot"
        testInstrumentationRunner = "com.williamsbot.HistoryStoreInstrumentation"
        minSdk = 26
        targetSdk = 36
        versionCode = resolvedVersionCode
        versionName = "4.64.72"
        buildConfigField("String", "SOURCE_REVISION", "\"$sourceRevision\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = if (cockpitPreview) ".cockpit.preview" else ".debug"
            versionNameSuffix = if (cockpitPreview) "-preview" else "-debug"
            isDebuggable = true

            if (debugKeystoreFile.exists() && !debugKeystorePassword.isNullOrBlank()) {
                signingConfig = signingConfigs.create("williamsDebug") {
                    storeFile = debugKeystoreFile
                    storePassword = debugKeystorePassword
                    storeType = "PKCS12"
                    keyAlias = "williams-debug"
                    keyPassword = debugKeystorePassword
                }
            }
        }

        release {
            isMinifyEnabled = false
            isShrinkResources = false
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )

            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.create("release") {
                    storeFile = rootProject.file(
                        keystoreProperties.getProperty("storeFile")
                    )
                    storePassword = keystoreProperties.getProperty("storePassword")
                    keyAlias = keystoreProperties.getProperty("keyAlias")
                    keyPassword = keystoreProperties.getProperty("keyPassword")
                }
            }
        }
    }

    // One deterministic exchange fixture; no test transport in the app APK.
    sourceSets.getByName("test").java.srcDir("src/testShared/java")
    sourceSets.getByName("androidTest").java.srcDir("src/testShared/java")

    if (cockpitPreview) {
        sourceSets.getByName("debug").res.srcDir("src/cockpitPreview/res")
    }

    lint {
        abortOnError = true
        warningsAsErrors = true
        // API 36 is the current stable Android target used by the project.
        // Lint also knows about API 37 preview and otherwise raises
        // OldTargetApi even though we intentionally do not ship against
        // the preview SDK yet.
        disable += "OldTargetApi"
        // As of 2026-11-11 the official Gradle 8.x release index ends at
        // 8.14.6. Android Lint has already flagged 8.14.7, which exists only
        // as an unreleased distribution snapshot. Do NOT upgrade the verified,
        // checksum-pinned wrapper to an unshipped Gradle snapshot to satisfy
        // a version recommendation. Scope this exception to that ONE detector;
        // abortOnError and warningsAsErrors still guard all other lint checks.
        // Revisit this exception when Gradle 8.14.7 is officially released.
        disable += "AndroidGradlePluginVersion"
        // Dependency freshness is reviewed separately; it must not block a stable SDK build.
        disable += "GradleDependency"
        disable += "DataExtractionRules"
        disable += "ObsoleteSdkInt"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    debugImplementation("androidx.compose.ui:ui-tooling")
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
}
