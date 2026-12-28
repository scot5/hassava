plugins {
    alias(libs.plugins.android.library)
}

// Shared on-device VAD (issue #54): the VadDetector interface, the Silero
// TFLite implementation, the model asset and the VAD decision state machine,
// used by both apps/android (VadAudioInput) and apps/wear (RaiseVad) so the
// code exists once instead of being mirrored between the app modules.
android {
    namespace = "hassava.vad"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        // Matches apps/android; raise together with the app.
        minSdk = 26
    }
    // JVM 11, matching the app modules. Gradle runs on a full JDK
    // (JAVA_HOME, see AGENTS.md): the IntelliJ JBR has no jlink.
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
    // Declared once here, not in each app module (issue #54).
    implementation(libs.tensorflow.lite)

    testImplementation(kotlin("test-junit5"))
    testImplementation(libs.kotlinx.coroutines.test)
}
