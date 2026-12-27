plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose.compiler)
}

// AGP 9 keeps the Android entry point in a plain app module (built-in Kotlin);
// the shared code lives in core/ behind the Android-KMP library plugin.
android {
    namespace = "hassava.wear"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        // Same applicationId as the phone app: the Wear OS Data Layer
        // requires matching package names on both sides (issue #46).
        applicationId = "hassava.app"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
    }
    buildFeatures {
        compose = true
    }
    buildTypes {
        release {
            // Sonar kotlin:S7204: obfuscation must be on for release builds.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    // JVM 11: the Compose and androidx libraries are built with JVM target 11,
    // and their inline functions cannot be inlined into 1.8 bytecode. Gradle
    // runs on a full JDK (JAVA_HOME, see AGENTS.md): the IntelliJ JBR has no
    // jlink, which javac targets above Java 8 need.
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

dependencies {
    implementation(project(":core"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.wear.compose.material)
    implementation(libs.androidx.wear.compose.foundation)
    implementation(libs.androidx.wear.input)
    implementation(libs.play.services.wearable)
    // On-device Silero VAD for raise to talk (issue #49), same dependency
    // and model asset as the phone app (issue #37).
    implementation(libs.tensorflow.lite)

    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.kotlinx.coroutines.test)
}
