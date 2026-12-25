// Root project of hassava. No code of its own; the modules are:
//   core/         shared Kotlin Multiplatform library, no UI (spec 01);
//                 Android target via AGP's Android-KMP library plugin
//   cli/          command-line test client for milestone 1 (typed text loop)
//   apps/android/ bare Android app for milestone 2 (voice loop); AGP 9 keeps
//                 the entry point in a plain app module that depends on :core
//
// Dependency versions are locked (gradle.lockfile in each module, committed).
// After changing a version in gradle/libs.versions.toml, regenerate the locks
// with ./gradlew --write-locks --write-verification-metadata sha256 and commit
// the updated files in the same change.
allprojects {
    dependencyLocking {
        lockAllConfigurations()
    }
}
