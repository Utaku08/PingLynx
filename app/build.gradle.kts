import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.isFile) {
        keystorePropsFile.inputStream().use(::load)
    }
}

fun signingProp(propKey: String, envKey: String): String? =
    keystoreProps.getProperty(propKey)?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv(envKey)?.trim()?.takeIf { it.isNotEmpty() }

val releaseStoreFilePath = signingProp("storeFile", "PINGLYNX_KEYSTORE_PATH")
val releaseStorePassword = signingProp("storePassword", "PINGLYNX_KEYSTORE_PASS")
val releaseKeyAlias = signingProp("keyAlias", "PINGLYNX_KEY_ALIAS")
val releaseKeyPassword = signingProp("keyPassword", "PINGLYNX_KEY_PASS")
val hasReleaseSigning =
    releaseStoreFilePath != null &&
        file(releaseStoreFilePath).isFile &&
        releaseStorePassword != null &&
        releaseKeyAlias != null &&
        releaseKeyPassword != null

android {
    namespace = "com.example.wiprober"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.pinglynx.app"
        minSdk = 30
        targetSdk = 36
        versionCode = 301
        versionName = "3.0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    base {
        archivesName = "PingLynx-v${defaultConfig.versionName}"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFilePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    // Opt-in isolated package for testing the same R8 rules on a device.
    if (providers.gradleProperty("r8Validation").isPresent) {
        buildTypes.create("r8Validation") {
            initWith(buildTypes.getByName("release"))
            applicationIdSuffix = ".r8validation"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            proguardFile("r8-validation-rules.pro")
        }
        testBuildType = "r8Validation"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }

    buildFeatures {
        viewBinding = false
        compose = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = true
    }

    // ProcessBuilder launches iperf3 from the installer's executable native library directory.
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/libiperf3_exec.so" // Already stripped by the NDK build.
    }

    // Universal APK configuration - includes all ABIs
    splits {
        abi {
            isEnable = false // Disable split APKs to create universal APK
        }
    }

}

dependencies {

    implementation(project(":core:core-model"))
    implementation(project(":core:core-system"))
    implementation(project(":core:core-storage"))
    implementation(project(":core:core-ui"))
    implementation(project(":engines:engine-bus"))
    implementation(project(":engines:engine-radio"))
    implementation(project(":engines:engine-network"))
    implementation(project(":engines:engine-tracking"))
    implementation(project(":engines:engine-spatial-rf"))
    implementation(project(":engines:engine-security"))
    implementation(project(":engines:engine-export"))
    implementation(project(":engines:engine-ai"))
    implementation(project(":features:feature-mapper"))
    implementation(project(":features:feature-settings"))
    implementation(project(":features:feature-dashboard"))
    implementation(project(":features:feature-speedtest"))
    implementation(project(":features:feature-analyzer"))
    implementation(project(":features:feature-net-diag"))
    implementation(project(":features:feature-projects-esx"))
    implementation(project(":features:feature-privacy-shield"))
    implementation(project(":features:feature-lan-discovery"))
    implementation(project(":features:feature-sysadmin-tools"))
    implementation(project(":features:feature-ai-assistant"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    implementation("io.coil-kt:coil:2.7.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("com.github.chrisbanes:PhotoView:2.3.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    val cameraxVersion = "1.4.2"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation(libs.androidx.camera.view)
    // Official ARCore SDK (Apache-2.0, runtime-optional via com.google.ar.core=optional; zero forced Play Store install).
    implementation("com.google.ar:core:1.48.0")

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
}
