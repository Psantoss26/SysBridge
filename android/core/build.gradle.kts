// Protocolo de SysBridge en Kotlin puro: se prueba en el PC contra el sysbridged real.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

tasks.test {
    // Ruta del repo para arrancar el daemon de desarrollo en las pruebas de integración.
    systemProperty("sysbridge.repo", rootProject.projectDir.parentFile.absolutePath)
    testLogging { events("passed", "failed", "skipped"); showStandardStreams = false }
}
