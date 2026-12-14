package com.happycodelucky.backgrounder.ios

import com.happycodelucky.backgrounder.NetworkRequirement
import com.happycodelucky.backgrounder.WorkConstraints
import com.happycodelucky.backgrounder.WorkInput

internal fun IOSStateStore.writeOnSchedule(
    taskId: String,
    kind: IOSStateStore.Kind,
    input: WorkInput,
    ephemeral: Boolean,
    intervalMs: Long?,
    nextRunEpochMs: Long,
    networkRequired: NetworkRequirement,
) = save(
    taskId,
    IOSStateStore.Record(
        kind,
        input,
        ephemeral,
        intervalMs,
        nextRunEpochMs,
        WorkConstraints(networkRequired = networkRequired),
    ),
)

internal fun IOSStateStore.setActive(
    id: String,
    active: Boolean,
) = save(id, requireNotNull(read(id)).copy(active = active))

internal fun IOSStateStore.setAttempt(
    id: String,
    attempt: Int,
) = save(id, requireNotNull(read(id)).copy(attempt = attempt))
