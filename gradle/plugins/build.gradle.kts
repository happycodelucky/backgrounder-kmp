/*
 * Backgrounder — gradle/plugins plugin host.
 *
 * `kotlin-dsl` compiles the precompiled script plugins under src/main/kotlin.
 */

plugins {
    `kotlin-dsl`
}

dependencies {
    implementation(libs.dokka.gradle.plugin)
}
