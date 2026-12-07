package com.example.fitnotes.ui

import com.example.fitnotes.data.InputRules
import com.example.fitnotes.data.LoadMode
import com.example.fitnotes.data.WorkoutSet
import com.example.fitnotes.data.optionalNonNegative

/** Only the logger uses these previews. History, backups and progression still use Room. */
internal data class LoggerSavePreview(
    val sessionKey: String,
    val exerciseKey: String,
    val row: NotebookSet,
    val previousKey: String? = null,
    val committedKey: String? = null,
    val baselineKeys: Set<String> = emptySet(),
) {
    val displayKey get() = committedKey ?: previousKey ?: row.key

    private fun sameValues(other: NotebookSet): Boolean =
        other.weight == row.weight && other.reps == row.reps && other.comment == row.comment &&
            other.distance == row.distance && other.seconds == row.seconds && other.unit == row.unit &&
            other.local?.loadMode == row.local?.loadMode

    fun isObserved(sets: List<NotebookSet>): Boolean = committedKey?.let { key ->
        sets.any { it.key == key && sameValues(it) }
    } ?: false

    fun isVisible(sets: List<NotebookSet>): Boolean {
        if (isObserved(sets)) return false
        if (committedKey != null || previousKey != null) return true
        // Room can emit before the writer returns the generated ID. Avoid showing
        // a second row during that handoff, without suppressing an identical old set.
        val targetId = row.local?.targetId
        return sets.none {
            if (targetId != null) it.local?.targetId == targetId
            else it.key !in baselineKeys && sameValues(it) && it.local?.targetId == null
        }
    }
}

internal fun loggerRows(saved: List<NotebookSet>, previews: List<LoggerSavePreview>): List<NotebookSet> =
    previews.fold(saved) { rows, preview ->
        if (!preview.isVisible(saved)) rows
        else {
            val key = preview.displayKey
            val row = preview.row.copy(key = key)
            if (rows.any { it.key == key }) rows.map { if (it.key == key) row else it }
            else rows + row
        }
    }

internal fun strengthLoggerPreview(
    entryId: Long, old: NotebookSet?, weight: String, reps: String, comment: String, mode: String,
    targetId: Long? = old?.local?.targetId,
): NotebookSet {
    require(mode in LoadMode.values) { "Choose a valid load mode." }
    require(comment.length <= 10000) { "Comment is too long." }
    val weightSpecified = weight.isNotBlank() && mode != LoadMode.REPS_ONLY
    val values = InputRules.parseSet(if (weightSpecified) weight else "0", reps)
    val base = old?.local ?: WorkoutSet(entryId = entryId, weightKg = 0.0, reps = 0, position = -1)
    val local = base.copy(weightKg = values.weightKg, reps = values.reps, comment = comment,
        loadMode = mode, weightSpecified = weightSpecified, targetId = targetId)
    return NotebookSet(old?.key ?: (targetId?.let { "pending-target:$it" } ?: "pending-set:$entryId"),
        values.weightKg.takeIf { weightSpecified }, values.reps, local.distance, local.distanceUnit,
        local.durationSeconds, comment, local = local)
}

internal fun cardioLoggerPreview(
    entryId: Long?, old: NotebookSet?, distance: String, unit: String, seconds: String, comment: String,
): NotebookSet {
    val dist = optionalNonNegative(distance)
    val duration = optionalNonNegative(seconds)
    require(dist != null || duration != null) { "Enter distance or time." }
    require(unit in listOf("m", "km", "ft", "mi") && comment.length <= 10000) { "Check the distance unit and comment." }
    val base = old?.local ?: entryId?.let { WorkoutSet(entryId = it, weightKg = 0.0, reps = 0, position = -1) }
    // saveCardio stores a fresh cardio record rather than retaining strength metadata.
    val local = base?.let { WorkoutSet(id = it.id, entryId = it.entryId, weightKg = 0.0, reps = 0, position = it.position,
        distance = dist, distanceUnit = unit.takeIf { dist != null }, durationSeconds = duration, comment = comment) }
    return NotebookSet(old?.key ?: "pending-cardio", null, null, dist, unit.takeIf { dist != null }, duration, comment, local = local)
}
