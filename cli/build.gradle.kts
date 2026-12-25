plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.core)
}

application {
    mainClass = "hassava.cli.MainKt"
}

tasks.named<JavaExec>("run") {
    // The REPL reads from stdin; wire it through or readLine() sees nothing.
    standardInput = System.`in`
}
