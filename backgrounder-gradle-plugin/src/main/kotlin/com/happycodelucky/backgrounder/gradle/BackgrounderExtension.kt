package com.happycodelucky.backgrounder.gradle

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty

/**
 * `backgrounder { }` block.
 *
 * ```kotlin
 * backgrounder {
 *     iosInfoPlist = file("../iOSApp/App/Info.plist")
 * }
 * ```
 */
public abstract class BackgrounderExtension {
    /**
     * The iOS app's `Info.plist`. When set, `updateBackgrounderInfoPlist`
     * rewrites its `BGTaskSchedulerPermittedIdentifiers` array from the
     * collected ids. When unset, only the manifest is produced.
     */
    public abstract val iosInfoPlist: RegularFileProperty

    /**
     * The iOS app's bundle identifier. When set, `updateBackgrounderInfoPlist`
     * also adds the library's default tick identifier,
     * `<bundle id>.backgrounder-tick`, to the array — the id `BackgroundTaskManager.shared`
     * uses on iOS when the app never calls `BackgroundTaskManager.create(tickIdentifier:)`.
     * Leave unset if you pass your own tick identifier and annotate it.
     */
    public abstract val iosBundleIdentifier: Property<String>

    /**
     * Name of the compile task whose class output is scanned. Defaults to
     * the first of `compileKotlinJvm`, `compileAndroidMain`, `compileKotlin`
     * that exists in the project, in that order.
     */
    public abstract val scanCompileTask: Property<String>

    /**
     * Where the collected ids are written, one per line, sorted. Defaults to
     * `build/backgrounder/task-ids.txt`.
     */
    public abstract val manifest: RegularFileProperty

    /**
     * Log a warning for ids that don't follow the reverse-DNS convention
     * (`com.example.app.sync`). Never an error — the shape is a convention,
     * not a rule. Defaults to `true`.
     */
    public abstract val warnOnNonReverseDns: Property<Boolean>

    /** Identifiers registered outside Kotlin, including Swift and third-party handlers. */
    public abstract val extraIdentifiers: SetProperty<String>

    /** Keep existing identifiers by default. Disable only when the full list is managed by Gradle. */
    public abstract val preserveExisting: Property<Boolean>

    /** Fail if the expected identifiers are missing without modifying the file. */
    public abstract val validateOnly: Property<Boolean>

    /** Additional JVM class directories or JARs supplied by other modules. */
    public abstract val additionalClasses: ConfigurableFileCollection
}
