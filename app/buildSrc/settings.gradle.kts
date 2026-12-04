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
