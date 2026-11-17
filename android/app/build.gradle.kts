import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    // Capturas de las pantallas en la JVM (Robolectric): ./gradlew :app:recordRoborazziDebug
    id("io.github.takahirom.roborazzi")
}

// Firma de la APK de release: keystore.properties (no se sube al repo; ver tools/crear-clave-apk.sh) o
// variables de entorno SYSBRIDGE_KEYSTORE, SYSBRIDGE_KEYSTORE_PASSWORD, SYSBRIDGE_KEY_ALIAS y
// SYSBRIDGE_KEY_PASSWORD. Sin ellas, assembleRelease deja una APK sin firmar.
val signing = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
    System.getenv("SYSBRIDGE_KEYSTORE")?.let { setProperty("storeFile", it) }
    System.getenv("SYSBRIDGE_KEYSTORE_PASSWORD")?.let { setProperty("storePassword", it) }
    System.getenv("SYSBRIDGE_KEY_ALIAS")?.let { setProperty("keyAlias", it) }
    System.getenv("SYSBRIDGE_KEY_PASSWORD")?.let { setProperty("keyPassword", it) }
}

android {
    namespace = "com.psantoss26.sysbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.psantoss26.sysbridge"
        minSdk = 30
        targetSdk = 35
        versionCode = 9
        versionName = "0.9.0"
    }

    signingConfigs {
        if (signing.getProperty("storeFile") != null) create("release") {
            storeFile = file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    // registerForActivityResult necesita fragment ≥ 1.3; play-services trae uno antiguo.
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material3:material3-adaptive-navigation-suite")
    // Widget de la pantalla de inicio.
    implementation("androidx.glance:glance-appwidget:1.1.1")
    implementation("androidx.glance:glance-material3:1.1.1")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.32.2")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.32.2")
    testImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
