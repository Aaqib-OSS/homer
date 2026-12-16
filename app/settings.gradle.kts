// The entry point of every Gradle build: the subprojects and project-wide plugin and repository configuration.

pluginManagement {
    // Central first: the Plugin Portal redirects Central-hosted plugin dependencies there. Plugins Central
    // does not carry go to the Portal alone, so an error from Central cannot fail them (ADR-0115).
    repositories {
        exclusiveContent {
            forRepository { gradlePluginPortal() }
            filter {
                includeModule("com.github.jk1.dependency-license-report", "com.github.jk1.dependency-license-report.gradle.plugin")
                includeModule("com.github.jk1", "gradle-license-report")
                includeModule("info.solidsoft.pitest", "info.solidsoft.pitest.gradle.plugin")
                includeModule("info.solidsoft.gradle.pitest", "gradle-pitest-plugin")
                includeModule("org.gradle.toolchains.foojay-resolver-convention", "org.gradle.toolchains.foojay-resolver-convention.gradle.plugin")
                includeModule("org.gradle.toolchains", "foojay-resolver")
                includeModule("org.owasp.dependencycheck", "org.owasp.dependencycheck.gradle.plugin")
                includeModule("org.owasp", "dependency-check-gradle")
            }
        }
        // Google's mirror of Central before Central itself, which rate-limits CI runners (ADR-0084); a 404 falls through.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    // Use the Foojay Toolchains plugin to automatically download JDKs required by subprojects.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    // Use Maven Central as the default repository (where Gradle will download dependencies) in all subprojects.
    @Suppress("UnstableApiUsage")
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
    }
}

include(":app")
include(":agentdebug")
include(":runner-protocol")
include(":homer-runner")
include(":e2e")
include(":architecture")
//include(":utils")

rootProject.name = "Homer"
