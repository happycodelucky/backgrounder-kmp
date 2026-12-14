/*
 * Backgrounder — KMP background work scheduling library.
 *
 * /backgrounder is the headless KMP core module; /background-monitor is the
 * optional instrumentation layer. /backgrounder-testing supplies isolated test fixtures. Directory names match
 * the Gradle module names and the published Maven artifact ids
 * (`com.happycodelucky.backgrounder:backgrounder` / `:background-monitor`),
 * mirroring the convention used by Ktor, kotlinx, and our sibling
 * `com.happycodelucky.reachable:reachable` library — the redundant ":shared"
 * coordinate would only add noise once published.
 *
 * KMP consumers resolve via Maven Central. Swift consumers use a version
 * tag whose Package.swift references the corresponding GitHub Release asset.
 */

@file:Suppress("UnstableApiUsage")

pluginManagement {
    includeBuild("gradle/plugins")
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    // Project-level repos win; subprojects must not redeclare.
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "backgrounder"

include(":backgrounder")
include(":background-monitor")
include(":backgrounder-testing")
include(":backgrounder-gradle-plugin")
