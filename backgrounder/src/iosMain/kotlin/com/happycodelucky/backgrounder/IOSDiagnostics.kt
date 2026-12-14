// ExperimentalForeignApi: required by cinterop FFI types
// (NSBundle, NSArray casts). Stable in practice.
@file:OptIn(ExperimentalForeignApi::class)

package com.happycodelucky.backgrounder

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSBundle

/** The builder supplies the tick id and the one-shots that need individual entries. */
internal actual fun platformDiagnostics(
    registry: WorkerRegistry,
    isStarted: Boolean,
): PlatformDiagnostics = inspectIdentifiers(isStarted, registry.registeredIds())

internal fun inspectIdentifiers(
    isStarted: Boolean,
    required: Collection<String>,
    permitted: Set<String> = readPermittedIdentifiers(),
): PlatformDiagnostics {
    val findings = mutableListOf<PlatformDiagnostic>()

    if (!isStarted) {
        findings.add(PlatformDiagnostic.RegistryNotSealed)
    }

    required.distinct().forEach { id ->
        if (id !in permitted) {
            findings.add(PlatformDiagnostic.MissingInfoPlistEntry(taskId = id))
        }
    }

    return PlatformDiagnostics(findings)
}

/**
 * Read `BGTaskSchedulerPermittedIdentifiers` from the main bundle's
 * Info.plist. Returns an empty set when the key is missing or the array
 * contains non-string entries — the caller treats either case as "no ids
 * permitted", which produces a [PlatformDiagnostic.MissingInfoPlistEntry]
 * for every registered id (the most useful signal at app startup).
 */
private fun readPermittedIdentifiers(): Set<String> {
    val raw = NSBundle.mainBundle.objectForInfoDictionaryKey(KEY) ?: return emptySet()

    @Suppress("UNCHECKED_CAST")
    val list = raw as? List<*> ?: return emptySet()
    return list.filterIsInstance<String>().toSet()
}

private const val KEY = "BGTaskSchedulerPermittedIdentifiers"
