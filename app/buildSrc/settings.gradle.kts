pluginManagement {
    // Central first: the Plugin Portal redirects Central-hosted plugin dependencies there. Plugins Central
    // does not carry go to the Portal alone, so an error from Central cannot fail them (ADR-0115).
    repositories {
        exclusiveContent {
            forRepository { gradlePluginPortal() }
            filter {
                includeModule("org.gradle.kotlin.kotlin-dsl", "org.gradle.kotlin.kotlin-dsl.gradle.plugin")
                includeModule("org.gradle.kotlin", "gradle-kotlin-dsl-plugins")
                includeModule("org.jlleitschuh.gradle.ktlint", "org.jlleitschuh.gradle.ktlint.gradle.plugin")
                includeModule("org.jlleitschuh.gradle", "ktlint-gradle")
            }
        }
        // Google's mirror of Central before Central itself, which rate-limits CI runners (ADR-0084); a 404 falls through.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {

    // Use Maven Central and the Gradle Plugin Portal for resolving dependencies in the shared build logic (`buildSrc`) project.
    @Suppress("UnstableApiUsage")
    repositories {
        exclusiveContent {
            forRepository { gradlePluginPortal() }
            filter {
                includeModule("org.jlleitschuh.gradle", "ktlint-gradle")
            }
        }
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }

    // Reuse the version catalog from the main build.
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "buildSrc"
