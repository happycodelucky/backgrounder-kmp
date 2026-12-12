/*
 * Backgrounder — gradle/plugins included build.
 *
 * Hosts the precompiled convention plugin (`backgrounder.llms-txt`) that packs
 * Dokka-generated `llms.txt` + `llms-full.txt` into every published jar and AAR.
 * Wired into the main build via `pluginManagement { includeBuild("gradle/plugins") }`
 * in the root settings.gradle.kts.
 */

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
    versionCatalogs {
        // Share the main build's catalog so plugin versions stay single-sourced
        // in gradle/libs.versions.toml (CLAUDE.md §2, §10).
        create("libs") {
            from(files("../../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "plugins"
