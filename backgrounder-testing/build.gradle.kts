@file:Suppress("UnstableApiUsage")

import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.dokka)
    id("backgrounder.llms-txt")
}

val jvmBytecodeTarget =
    JvmTarget.fromTarget(
        libs.versions.jvm.target
            .get(),
    )

kotlin {
    explicitApi()

    applyDefaultHierarchyTemplate()

    iosArm64()
    iosSimulatorArm64()
    macosArm64()
    jvm {
        compilerOptions {
            jvmTarget.set(jvmBytecodeTarget)
        }
    }

    android {
        namespace = "com.happycodelucky.backgrounder.testing"
        compileSdk =
            libs.versions.android.compile.sdk
                .get()
                .toInt()
        aarMetadata {
            minCompileSdk =
                libs.versions.android.min.compile.sdk
                    .get()
                    .toInt()
        }
        minSdk =
            libs.versions.android.min.sdk
                .get()
                .toInt()

        withHostTestBuilder { /* enables androidUnitTest */ }

        compilerOptions {
            jvmTarget.set(jvmBytecodeTarget)
        }
    }

    compilerOptions {
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_4)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_4)
    }

    // Track the same experimental ABI baseline as the core module until Gradle stabilizes it.
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation { }

    sourceSets {
        commonMain.dependencies {
            api(project(":backgrounder"))
            api(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.atomicfu)
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }

        getByName("androidHostTest").dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

mavenPublishing {
    publishToMavenCentral(automaticRelease = false)
    signAllPublications()

    coordinates(
        groupId = "com.happycodelucky.backgrounder",
        artifactId = "backgrounder-testing",
        version = project.version.toString(),
    )

    pom {
        name.set("Backgrounder Testing")
        description.set("In-memory scheduling and worker fixtures for Backgrounder consumer tests.")
        url.set("https://github.com/happycodelucky/backgrounder-kmp")
        inceptionYear.set("2026")

        licenses {
            license {
                name.set("Apache License 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("happycodelucky")
                name.set("Paul Bates")
                url.set("https://github.com/happycodelucky")
            }
        }
        scm {
            url.set("https://github.com/happycodelucky/backgrounder-kmp")
            connection.set("scm:git:https://github.com/happycodelucky/backgrounder-kmp.git")
            developerConnection.set("scm:git:ssh://git@github.com/happycodelucky/backgrounder-kmp.git")
        }
    }
}
