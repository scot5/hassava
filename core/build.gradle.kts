plugins {
    alias(libs.plugins.kotlin.multiplatform)
    // AGP 9: the Android target of a KMP module uses the Android-KMP library
    // plugin; com.android.library is no longer compatible with KMP.
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    // JVM: command-line test client (milestone 1) and desktop later.
    jvm()
    // Android: the voice-loop app (milestone 2); Wear OS joins later.
    android {
        namespace = "hassava.core"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        // Matches apps/android; raise together with the app.
        minSdk = 26
        compilerOptions {
            // JVM 11, matching apps/android. Gradle runs on a full JDK
            // (JAVA_HOME, see AGENTS.md): the IntelliJ JBR has no jlink.
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            // api, not implementation: DeviceCommand.arguments exposes
            // JsonObject in the public DeviceController interface, so app
            // modules that implement it need the type on their compile
            // classpath (spec 01: platform features sit behind these
            // interfaces).
            api(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
        }
        jvmMain.dependencies {
            implementation(libs.ktor.client.cio)
        }
        androidMain.dependencies {
            implementation(libs.ktor.client.okhttp)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(kotlin("test"))
        }
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
