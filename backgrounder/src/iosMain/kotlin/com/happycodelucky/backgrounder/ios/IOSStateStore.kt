package com.happycodelucky.backgrounder.ios

import com.happycodelucky.backgrounder.BackoffPolicy
import com.happycodelucky.backgrounder.ExecutionHint
import com.happycodelucky.backgrounder.NetworkRequirement
import com.happycodelucky.backgrounder.WorkConstraints
import com.happycodelucky.backgrounder.WorkInput
import com.russhwolf.settings.Settings
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

/** One value per task, including the original constraints and the identity of this submission. */
internal class IOSStateStore(private val settings: Settings) {
    // MUST NOT call suspend functions inside this block
    private val lock = SynchronizedObject()
    private val running = mutableSetOf<String>()
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    enum class Kind { OneShot, Periodic }

    @Serializable
    data class Record(
        val kind: Kind,
        val input: WorkInput,
        val ephemeral: Boolean,
        val intervalMs: Long?,
        val nextRunEpochMs: Long,
        val constraints: WorkConstraints,
        val backoff: BackoffPolicy = BackoffPolicy.exponential(),
        val hint: ExecutionHint = ExecutionHint.Standard,
        val attempt: Int = 0,
        val active: Boolean = true,
        val generation: String = Uuid.random().toString(),
    )

    /** Serializes synchronous submissions with replace, cancel and completion. Never execute workers or listeners here. */
    fun <T> transaction(block: () -> T): T = synchronized(lock) { block() }

    fun claim(id: String): Record? =
        transaction {
            read(id)?.takeIf { it.active && it.kind == Kind.OneShot && running.add(it.generation) }
        }

    fun release(record: Record) = transaction { running.remove(record.generation) }

    fun reconcile(
        id: String,
        candidate: Record,
    ) = transaction {
        if (candidate.generation !in running && read(id) == candidate) clear(id)
    }

    fun read(id: String): Record? =
        transaction {
            val raw = settings.getStringOrNull("tasks.$id.record_v3")
            if (raw == null) migrate(id) else runCatching { json.decodeFromString<Record>(raw) }.getOrNull()
        }

    fun save(
        id: String,
        record: Record,
    ) = transaction {
        settings.putString("tasks.$id.record_v3", json.encodeToString(record))
    }

    // v1 omitted network_required. Both old layouts used one key per field.
    private fun migrate(id: String): Record? {
        val base = "tasks.$id."
        if (settings.getInt(base + "schema_version", 0) !in 1..2) return null
        val kind =
            when (settings.getStringOrNull(base + "kind")) {
                "oneshot" -> Kind.OneShot
                "periodic" -> Kind.Periodic
                else -> return null
            }
        val network = settings.getStringOrNull(base + "network_required")
        val input = settings.getStringOrNull(base + "input") ?: return null
        val record =
            Record(
                kind = kind,
                input = runCatching { WorkInput.fromJson(input) }.getOrNull() ?: return null,
                ephemeral = settings.getBoolean(base + "ephemeral", false),
                intervalMs = settings.getLongOrNull(base + "interval_ms"),
                nextRunEpochMs = settings.getLongOrNull(base + "next_run_epoch_ms") ?: return null,
                constraints =
                    WorkConstraints(
                        networkRequired =
                            NetworkRequirement.entries.firstOrNull { it.name == network }
                                ?: NetworkRequirement.None,
                    ),
                attempt = settings.getInt(base + "attempt", 0),
                active = settings.getBoolean(base + "active", false),
            )
        save(id, record)
        clearLegacy(id)
        return record
    }

    private fun clearLegacy(id: String) {
        listOf(
            "schema_version",
            "kind",
            "active",
            "ephemeral",
            "interval_ms",
            "attempt",
            "input",
            "last_result",
            "last_run_epoch_ms",
            "next_run_epoch_ms",
            "network_required",
        ).forEach {
            settings.remove("tasks.$id.$it")
        }
    }

    fun clear(taskId: String) =
        transaction {
            if (settings.hasKey("tasks.$taskId.schema_version")) clearLegacy(taskId)
            settings.remove("tasks.$taskId.record_v3")
        }

    fun knownTaskIds(): Set<String> =
        transaction {
            settings.keys
                .filter { it.startsWith("tasks.") && (it.endsWith(".schema_version") || it.endsWith(".record_v3")) }
                .map { it.removePrefix("tasks.").substringBeforeLast('.') }
                .sorted()
                .toSet()
        }

    fun readKind(id: String) = read(id)?.kind

    fun readActive(id: String) = read(id)?.active == true

    fun readEphemeral(id: String) = read(id)?.ephemeral == true

    fun readNetworkRequired(id: String) = read(id)?.constraints?.networkRequired ?: NetworkRequirement.None

    fun readNextRunEpochMs(id: String) = read(id)?.nextRunEpochMs

    fun readAttempt(id: String) = read(id)?.attempt ?: 0
}
