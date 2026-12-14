package com.happycodelucky.backgrounder.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask

/**
 * Rewrites `BGTaskSchedulerPermittedIdentifiers` in [infoPlist] from [manifest].
 *
 * Untracked on purpose: the plist is both read and written, and it lives in
 * the app repo outside Gradle's build directory. Gradle can't fingerprint an
 * in-place edit sensibly, and the rewrite is idempotent and cheap, so it
 * simply runs every time it's requested.
 */
@UntrackedTask(because = "edits the iOS Info.plist in place; idempotent and cheap")
public abstract class UpdateInfoPlistTask : DefaultTask() {
    public companion object {
        /** Mirrors `DEFAULT_TICK_SUFFIX` in `:backgrounder`'s `BackgroundTaskManager.ios.kt`; keep in sync. */
        public const val DEFAULT_TICK_SUFFIX: String = ".backgrounder-tick"
    }

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val manifest: RegularFileProperty

    @get:Internal
    public abstract val infoPlist: RegularFileProperty

    /**
     * The library's default iOS tick identifier, derived from
     * `backgrounder.iosBundleIdentifier`. Added to the array when present.
     */
    @get:Input
    @get:Optional
    public abstract val defaultTickIdentifier: Property<String>

    /** Identifiers registered outside Kotlin, including Swift and third-party handlers. */
    @get:Input
    public abstract val extraIdentifiers: SetProperty<String>

    /** Keep existing identifiers by default. Disable only when the full list is managed by Gradle. */
    @get:Input
    public abstract val preserveExisting: Property<Boolean>

    /** Fail if the expected identifiers are missing without modifying the file. */
    @get:Input
    public abstract val validateOnly: Property<Boolean>

    @TaskAction
    public fun update() {
        val plistFile = infoPlist.get().asFile
        if (!plistFile.isFile) {
            throw GradleException("Backgrounder: iosInfoPlist '${plistFile.path}' does not exist.")
        }
        val ids =
            buildSet {
                addAll(
                    manifest
                        .get()
                        .asFile
                        .readLines()
                        .filter { it.isNotEmpty() },
                )
                defaultTickIdentifier.orNull?.let { add(it) }
            }
        val before = plistFile.readText()
        val declared = ids + extraIdentifiers.get()
        declared.forEach { id ->
            TaskIdRules.problem(id)?.let { throw GradleException("Invalid permitted identifier '$id' $it") }
        }
        val current = InfoPlistRewriter.identifiers(before)
        val expected = if (preserveExisting.get()) declared + current else declared
        if (validateOnly.get()) {
            if (expected != current) {
                throw GradleException("Missing identifiers: ${expected - current}. Unexpected identifiers: ${current - expected}")
            }
            return
        }
        val after = if (expected == current) before else InfoPlistRewriter.rewrite(before, expected)
        if (after == before) {
            logger.lifecycle("Backgrounder: ${plistFile.name} already lists ${expected.size} permitted identifier(s); no change.")
            return
        }
        plistFile.writeText(after)
        logger.lifecycle("Backgrounder: wrote ${expected.size} permitted identifier(s) to ${plistFile.path}")
    }
}
