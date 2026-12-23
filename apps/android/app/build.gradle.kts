import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun buildConfigString(value: String): String {
    val escaped = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "")
    return "\"$escaped\""
}

val defaultInternalHosts = localProps.getProperty("thermiq.internalHosts")
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: "192.168.1.100,100.64.0.10"

val defaultExternalUrl = localProps.getProperty("thermiq.externalUrl")
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: "http://thermiq.example.net:8081"

val appUpdateSecret = localProps.getProperty("thermiq.updateSecret")
    ?.trim()
    .orEmpty()

val releaseKeystorePath = localProps.getProperty("thermiq.keystorePath")?.trim().orEmpty()
val releaseKeystorePassword = localProps.getProperty("thermiq.keystorePassword")?.trim().orEmpty()
val releaseKeyAlias = localProps.getProperty("thermiq.keyAlias")?.trim().orEmpty()
val releaseKeyPassword = localProps.getProperty("thermiq.keyPassword")?.trim().orEmpty()
val releaseKeystoreFile = releaseKeystorePath.takeIf { it.isNotEmpty() }?.let { rootProject.file(it) }
val hasReleaseSigning = releaseKeystoreFile != null &&
    releaseKeystoreFile.exists() &&
    releaseKeystorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty()

android {
    namespace = "com.thermiq.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.thermiq.android"
        minSdk = 26
        targetSdk = 37
        versionCode = 3
        versionName = "0.2.1"

        buildConfigField("String", "DEFAULT_INTERNAL_HOSTS", buildConfigString(defaultInternalHosts))
        buildConfigField("String", "DEFAULT_EXTERNAL_URL", buildConfigString(defaultExternalUrl))
        buildConfigField("String", "APP_UPDATE_SECRET", buildConfigString(appUpdateSecret))
    }

    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = false
        shaders = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

tasks.withType<KotlinJvmCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
