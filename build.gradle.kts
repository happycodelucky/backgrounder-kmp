/*
 * Backgrounder — root build script.
 *
 * Plugins are declared here with `apply false`; they're applied in :backgrounder.
 * This keeps `gradle/libs.versions.toml` as the single source of truth for
 * versions (CLAUDE.md §10).
 */

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.android.kotlin.multiplatform.library) apply false
    alias(libs.plugins.skie) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.maven.publish) apply false
    // KSP is not used in v1 (no Koin Annotations, no codegen). Add when needed.

    // Dokka v2: Kotlin API doc generator. Produces HTML for the public API of
    // every source set. The HTML is copied into docs/api/ for mkdocs to bundle.
    alias(libs.plugins.dokka)
}

allprojects {
    group = "com.happycodelucky.backgrounder"
    // `version` lives in gradle.properties: the last version released from
    // main, bumped only by the release PR (scripts/changeset.py). CI stamps
    // non-release builds with `-Pversion=…-ci.N`; a pre-release passes its own
    // `-Pversion`. Nothing ever writes an override back.
    version = providers.gradleProperty("version").get()
}

// The root is never published, but Gradle still identifies it by group:name:version
// during dependency resolution. rootProject.name == "backgrounder" collides with
// :backgrounder's coordinates, so `dokka(project(":backgrounder"))` below silently
// resolved to the root itself and the API reference came out empty.
group = "com.happycodelucky.backgrounder.build"

subprojects {
    // ktlint wires onto whichever Kotlin plugin is present. CLAUDE.md §3:
    // "ktlint must pass." (detekt waits for a stable 2.x — see CLAUDE.md §3.)
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        apply(plugin = "org.jlleitschuh.gradle.ktlint")
    }
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        apply(plugin = "org.jlleitschuh.gradle.ktlint")
    }

    plugins.withId("org.jlleitschuh.gradle.ktlint") {
        configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
            version.set(libs.versions.ktlint.get())
            android.set(false)
            outputToConsole.set(true)
            ignoreFailures.set(false)
            filter {
                exclude { element -> element.file.path.contains("/build/generated/") }
                exclude("**/build/**")
                exclude("**/generated/**")
            }
        }

        tasks.withType<org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask>().configureEach {
            exclude { element -> element.file.path.contains("/build/generated/") }
        }
    }
}

// The root is the Dokka aggregator: moduleName here titles the multi-module
// publication; each published module keeps its own name (its Maven artifact id).
dokka {
    moduleName.set("Backgrounder")
}

dependencies {
    // Aggregate Dokka HTML from every published library module (Dokka v2 pattern).
    // :backgrounder-gradle-plugin is build tooling, not consumer API — left out.
    dokka(project(":backgrounder"))
    dokka(project(":background-monitor"))
    dokka(project(":backgrounder-testing"))
}

/**
 * Mirrors Dokka v2 HTML output into docs/api/, where mkdocs picks it up.
 *
 * The aggregated HTML lives at build/dokka/html after dokkaGeneratePublicationHtml.
 * mkdocs looks at docs/api/ when it builds the site; CI runs Dokka before mkdocs.
 * Sync rather than Copy so stale pages from an earlier run can't mask an empty
 * generation — docs/check.py asserts the reference is actually populated.
 */
tasks.register<Sync>("copyDokkaToDocs") {
    group = "documentation"
    description = "Mirrors aggregated Dokka HTML into docs/api/ for mkdocs."

    dependsOn("dokkaGeneratePublicationHtml")
    from(layout.buildDirectory.dir("dokka/html"))
    into(layout.projectDirectory.dir("docs/api"))
}
