package com.example.fitnotes.data

import androidx.room.withTransaction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SetValues(val weightKg: Double, val reps: Int)

object InputRules {
    const val MAX_WEIGHT = 10000.0
    const val MAX_REPS = 10000

    fun parseSet(weight: String, reps: String): SetValues {
        val normalized = weight.trim().replace(',', '.')
        require(Regex("[0-9]+(\\.[0-9]+)?").matches(normalized)) { "Enter a valid weight in kg (zero is allowed)." }
        require(Regex("[0-9]+").matches(reps.trim())) { "Enter a whole number of reps." }
        val kg = normalized.toDoubleOrNull()
        val count = reps.trim().toIntOrNull()
        require(kg != null && kg.isFinite() && kg in 0.0..MAX_WEIGHT) { "Weight must be between 0 and 10,000 kg." }
        require(count != null && count in 1..MAX_REPS) { "Reps must be between 1 and 10,000." }
        return SetValues(kg, count)
    }

    fun exerciseName(raw: String): String {
        val name = raw.trim().replace(Regex("\\s+"), " ")
        require(name.isNotEmpty() && name.length <= 100 && name.none { it.isISOControl() }) {
            "Exercise names must contain 1–100 readable characters."
        }
        return name
    }
}

fun weightText(weight: Double): String =
    java.math.BigDecimal.valueOf(weight).stripTrailingZeros().toPlainString()

fun optionalNonNegative(raw: String): Double? {
    if (raw.isBlank()) return null
    val text = raw.trim().replace(',', '.')
    require(Regex("[0-9]+(\\.[0-9]+)?").matches(text)) { "Enter a non-negative number." }
    return requireNotNull(text.toDoubleOrNull()).also { require(it.isFinite() && it >= 0) { "Value is out of range." } }
}

fun localSetText(set: WorkoutSet): String = buildList {
    if (set.reps > 0) add(when (set.loadMode) {
        LoadMode.BODYWEIGHT -> "Bodyweight + ${weightText(set.weightKg)} kg × ${set.reps} reps"
        LoadMode.ASSISTANCE -> "${weightText(set.weightKg)} kg assistance × ${set.reps} reps"
        LoadMode.REPS_ONLY -> "${set.reps} reps (reps only)"
        LoadMode.UNKNOWN -> if(set.weightSpecified) "${weightText(set.weightKg)} kg × ${set.reps} reps" else "${set.reps} reps"
        else -> "${weightText(set.weightKg)} kg × ${set.reps} reps"
    })
    set.distance?.let { add(weightText(it) + " " + set.distanceUnit) }
    set.durationSeconds?.let { add(weightText(it) + " seconds") }
}.joinToString(" · ")

fun orderedEntries(workout: WorkoutDetail) = workout.entries.sortedWith(compareBy({ it.entry.position }, { it.entry.id }))
fun orderedSets(entry: EntryDetail) = entry.sets.sortedWith(compareBy({ it.position }, { it.id }))

fun lastCompleted(
    workouts: List<WorkoutDetail>, exerciseId: Long, excludingWorkoutId: Long,
): Pair<WorkoutDetail, EntryDetail>? {
    val previous = workouts.filter { it.workout.id != excludingWorkoutId && it.workout.isComplete }
        .sortedWith(compareByDescending<WorkoutDetail> { it.workout.completedAt }.thenByDescending { it.workout.id })
    for (workout in previous) {
        val entry = workout.entries.firstOrNull { it.exercise.id == exerciseId && it.sets.isNotEmpty() }
        if (entry != null) return workout to entry
    }
    return null
}

fun sessionText(workouts: List<WorkoutDetail>): String {
    val date = SimpleDateFormat("HH:mm:ss XXX", Locale.getDefault())
    return buildString {
        appendLine("FitNotes training context")
        if (workouts.isEmpty()) appendLine("No completed sessions in this period.")
        workouts.forEach { detail ->
            val workout = detail.workout
            appendLine()
            appendLine(activitySummaryContext(detail))
            if (activitySummary(detail).sourceTiming) appendLine("Local recorded start: unknown; display uses the separate source interval.")
            if (!workout.isComplete) appendLine("In progress · saved data only")
            workout.effort?.let { appendLine("Effort: " + it) }
            workout.distance?.let { appendLine("Local distance: " + weightText(it) + " " + workout.distanceUnit) }
            orderedEntries(detail).forEach { entry ->
                appendLine(entry.exercise.name)
                orderedSets(entry).forEachIndexed { index, set ->
                    appendLine("  " + (index + 1) + ". " + localSetText(set))
                    if (set.comment.isNotBlank()) appendLine("    Comment: " + set.comment)
                }
                if (entry.sets.isEmpty()) appendLine("  No saved sets")
            }
            if (workout.notes.isNotBlank()) appendLine("Notes: " + workout.notes)
            appendLine(healthContext(detail.health))
        }
    }.trim()
}

class WorkoutRepository(val database: FitDatabase, private val restClock: RestClock? = null, private val wallClock: () -> Long = System::currentTimeMillis) {
    private val dao = database.dao()
    val exercises = dao.observeExercises()
    val workouts = dao.observeWorkouts()

    suspend fun start(): Long = database.withTransaction {
        dao.active()?.id ?: dao.insertWorkout(Workout(startedAt = wallClock(), lastActionAt = wallClock()))
    }

    suspend fun startActivity(type: String, label: String, title: String, notes: String, effort: String?): Long = database.withTransaction {
        require(dao.active() == null) { "Resume, finish or delete the unfinished session before starting another." }
        validateActivity(type, label, title, notes, effort, null, null)
        dao.insertWorkout(Workout(startedAt = wallClock(), lastActionAt = wallClock(), activityType = type,
            activityLabel = label.trim(), title = title.trim(), notes = notes.trim(), effort = effort))
    }

    suspend fun logPast(type: String, label: String, date: String, start: Long?, seconds: Double,
        title: String, notes: String, effort: String?, distance: Double?, unit: String?): Long = database.withTransaction {
        require(dao.active() == null) { "Finish or delete the unfinished session before logging a past activity." }
        require(validHistoryDate(date) && seconds.isFinite() && seconds > 0 && seconds <= 366 * 86400.0) { "Enter a valid date and positive duration." }
        require(start == null || (start > 0 && localWorkoutDate(Workout(startedAt = start)) == date)) { "Start time does not match the activity date." }
        validateActivity(type, label, title, notes, effort, distance, unit)
        dao.insertWorkout(Workout(startedAt = start ?: 0L, completedAt = start?.let { it + (seconds * 1000).toLong() },
            title = title.trim(), notes = notes.trim(), activityType = type, activityLabel = label.trim(), sessionDate = date,
            finished = true, durationSeconds = seconds, effort = effort, distance = distance, distanceUnit = if (distance == null) null else unit))
    }

    suspend fun saveActivityDetails(id: Long, title: String, notes: String, effort: String?, distance: Double?, unit: String?) = database.withTransaction {
        val old = requireNotNull(dao.workout(id)) { "Session no longer exists." }
        validateActivity(old.activityType, old.activityLabel, title, notes, effort, distance, unit)
        dao.updateWorkout(old.copy(lastActionAt = if (!old.isComplete && !old.historicalDraft) wallClock() else old.lastActionAt, title = title.trim(), notes = notes.trim(), effort = effort,
            distance = distance, distanceUnit = if (distance == null) null else unit))
    }

    private fun validateActivity(type: String, label: String, title: String, notes: String, effort: String?, distance: Double?, unit: String?) {
        require(ActivityType.entries.any { it.key == type }) { "Choose an activity." }
        require(type != "other" || (label.trim().isNotEmpty() && label.length <= 100)) { "Enter a custom activity label." }
        require(title.length <= 200 && notes.length <= 10000 && effort in listOf(null, "Easy", "Okay", "Hard")) { "Check the title, notes and effort." }
        require(distance == null || (type in listOf("running", "walking") && distance.isFinite() && distance >= 0 && unit in listOf("m", "km", "ft", "mi"))) { "Check distance and unit." }
    }

    suspend fun addExercise(workoutId: Long, exerciseId: Long) = database.withTransaction {
        requireNotNull(dao.workout(workoutId)) { "Session no longer exists." }
        dao.touchWorkout(workoutId, wallClock())
        requireNotNull(dao.exercise(exerciseId)) { "Exercise no longer exists." }
        val entries = dao.workoutEntries(workoutId)
        if (entries.none { it.exerciseId == exerciseId }) {
            dao.insertEntry(WorkoutExercise(workoutId = workoutId, exerciseId = exerciseId, position = (entries.maxOfOrNull { it.position } ?: -1) + 1))
        }
    }

    suspend fun addExercises(workoutId: Long, exerciseIds: List<Long>) = database.withTransaction {
        requireNotNull(dao.workout(workoutId)) { "Session no longer exists." }
        dao.touchWorkout(workoutId, wallClock())
        // Validate all selections before changing the workout; retain selection order.
        exerciseIds.distinct().forEach { requireNotNull(dao.exercise(it)) { "Exercise no longer exists." } }
        exerciseIds.distinct().forEach { addExercise(workoutId, it) }
    }

    suspend fun createExercise(workoutId: Long, rawName: String) = database.withTransaction {
        val name = InputRules.exerciseName(rawName)
        val key = name.lowercase(Locale.ROOT)
        val id = dao.exerciseByKey(key)?.id ?: dao.insertExercise(Exercise(name = name, nameKey = key))
        addExercise(workoutId, id)
    }

    suspend fun saveSet(entryId: Long, weight: String, reps: String, setId: Long? = null, comment: String = "",
        distance: String? = null, distanceUnit: String? = null, seconds: String? = null,
        targetId: Long? = null, loadMode: String? = null, isWarmUp: Boolean? = null, actualRir:String?=null, actualRpe:String?=null): Long = database.withTransaction {
        val entry = requireNotNull(dao.entry(entryId)) { "Exercise no longer belongs to this session." }
        dao.touchWorkout(entry.workoutId, wallClock())
        val old = setId?.let { requireNotNull(dao.set(it)) { "Set no longer exists." } }
        require(old == null || old.entryId == entryId) { "Set belongs to another exercise." }
        require(old==null || targetId==null || old.targetId==targetId) { "Editing a result cannot assign it to a different target." }
        val mode = loadMode ?: old?.loadMode ?: LoadMode.EXTERNAL
        require(mode in LoadMode.values) { "Choose a valid load mode." }
        val values = InputRules.parseSet(if (mode == LoadMode.REPS_ONLY || weight.isBlank()) "0" else weight, reps)
        require(mode != LoadMode.REPS_ONLY || values.weightKg == 0.0) { "Reps-only sets have no external load." }
        require(comment.length <= 10000) { "Comment is too long." }
        val link = old?.targetId ?: targetId
        val target = link?.let { requireNotNull(database.trainingDao().target(it)) { "Target no longer exists." } }
        require(target == null || (target.entryId == entryId && !target.skipped)) { "Choose an unskipped target in this exercise." }
        if (old == null && link != null) database.trainingDao().result(link)?.let { return@withTransaction it.id }
        val dist = distance?.let(::optionalNonNegative); val duration = seconds?.let(::optionalNonNegative)
        if (dist != null) require(distanceUnit in listOf("m", "km", "ft", "mi")) { "Choose a distance unit." }
        val savedId = if (old == null) {
            val workout = requireNotNull(dao.workout(entry.workoutId))
            dao.insertSet(WorkoutSet(entryId = entryId, weightKg = values.weightKg, reps = values.reps,
                position = (dao.entrySets(entryId).maxOfOrNull { it.position } ?: -1) + 1, comment = comment,
                distance = dist, distanceUnit = if (dist == null) null else distanceUnit, durationSeconds = duration,
                targetId = link, completedAt = if (!workout.isComplete && !workout.historicalDraft && workout.knownStart != null) wallClock() else null,
                loadMode = mode, isWarmUp = target?.isWarmUp ?: isWarmUp ?: false, weightSpecified = mode != LoadMode.REPS_ONLY && weight.isNotBlank()))
        } else {
            dao.updateSet(old.copy(weightKg = values.weightKg, reps = values.reps, comment = comment, loadMode = mode, isWarmUp = isWarmUp ?: old.isWarmUp, weightSpecified = mode != LoadMode.REPS_ONLY && weight.isNotBlank(),
                distance = if (distance == null) old.distance else dist,
                distanceUnit = if (distance == null) old.distanceUnit else if (dist == null) null else distanceUnit,
                durationSeconds = if (seconds == null) old.durationSeconds else duration))
            old.id
        }
        captureSetLoadContext(database,savedId,entry.exerciseId,old!=null,actualRir,actualRpe)
        savedId
    }

    suspend fun duplicateSet(id: Long) = database.withTransaction {
        val old = requireNotNull(dao.set(id)) { "Set no longer exists." }
        dao.entry(old.entryId)?.let { dao.touchWorkout(it.workoutId, wallClock()) }
        val next = (dao.entrySets(old.entryId).maxOfOrNull { it.position } ?: -1) + 1
        val id=dao.insertSet(old.copy(id = 0, position = next, targetId = null, completedAt =
            if (dao.workout(dao.entry(old.entryId)!!.workoutId)?.let { !it.isComplete && !it.historicalDraft } == true) wallClock() else null))
        database.loadDao().context(old.id)?.let{database.loadDao().putContext(it.copy(setId=id,rir=null,rpe=null))}
        id
    }

    suspend fun saveCardio(entryId: Long, distance: String, unit: String, seconds: String, comment: String, setId: Long? = null) = database.withTransaction {
        requireNotNull(dao.entry(entryId)) { "Exercise no longer belongs to this session." }.let { dao.touchWorkout(it.workoutId, wallClock()) }
        val dist = optionalNonNegative(distance)
        val duration = optionalNonNegative(seconds)
        require(dist != null || duration != null) { "Enter a distance or duration." }
        require(unit in listOf("m", "km", "ft", "mi") && comment.length <= 10000) { "Check the distance unit and comment." }
        val old = setId?.let { requireNotNull(dao.set(it)) { "Set no longer exists." } }
        require(old == null || old.entryId == entryId) { "Set belongs to another exercise." }
        val position = old?.position ?: ((dao.entrySets(entryId).maxOfOrNull { it.position } ?: -1) + 1)
        dao.insertOrUpdateCardio(old, WorkoutSet(id = old?.id ?: 0, entryId = entryId, weightKg = 0.0, reps = 0,
            position = position, distance = dist, distanceUnit = if (dist == null) null else unit, durationSeconds = duration, comment = comment))
    }

    private suspend fun FitDao.insertOrUpdateCardio(old: WorkoutSet?, value: WorkoutSet): Long {
        if (old == null) return insertSet(value)
        updateSet(value)
        return old.id
    }

    suspend fun deleteSet(id: Long) = database.withTransaction {
        val old = requireNotNull(dao.set(id)) { "Set no longer exists." }
        dao.set(id)?.let { set -> dao.entry(set.entryId)?.let { dao.touchWorkout(it.workoutId, wallClock()) } }
        val target = dao.set(id)?.targetId
        dao.deleteSet(id)
        if (target != null && database.trainingDao().timer()?.sourceTargetId == target) database.trainingDao().clearTimer()
        old
    }
    suspend fun restoreDeletedSet(old: WorkoutSet) = database.withTransaction {
        require(dao.entry(old.entryId)!=null) { "The exercise was removed; the set cannot be restored." }
        require(dao.set(old.id)==null) { "This set is already present." }
        val target=old.targetId?.let { id -> database.planDao().runTargets().firstOrNull{it.id==id&&it.entryId==old.entryId&&!it.skipped} }
        val association=target?.id?.takeIf{id->dao.sets().none{it.targetId==id}}
        if(dao.entrySets(old.entryId).any{it.position==old.position}) dao.entrySets(old.entryId).filter{it.position>=old.position}.sortedByDescending{it.position}.forEach{dao.updateSet(it.copy(position=it.position+1))}
        dao.insertSet(old.copy(targetId=association))
        // Undo restores an actual result; it is not a new completion or rest event.
    }
    suspend fun saveExerciseNote(entryId:Long,note:String)=database.withTransaction {
        require(note.length<=2000){"Exercise note is too long."}
        val entry=requireNotNull(dao.entry(entryId)){"Exercise no longer exists."}
        dao.updateEntry(entry.copy(planNote=note.trim()))
    }
    /** Replace only the remaining prescription; performed results keep their identity. */
    suspend fun swapExercise(entryId: Long, exerciseId: Long): Long = database.withTransaction {
        val old = requireNotNull(dao.entry(entryId)) { "Exercise no longer belongs to this workout." }
        requireNotNull(dao.exercise(exerciseId)) { "Choose an existing exercise." }
        require(old.exerciseId != exerciseId) { "Choose a different exercise." }
        val workout = requireNotNull(dao.workout(old.workoutId))
        require(workout.activityType == "strength") { "Swap exercises in a strength workout." }
        val saved = dao.entrySets(entryId)
        val entries = dao.workoutEntries(old.workoutId)
        val position = old.position + if (saved.isEmpty()) 0 else 1
        if (saved.isNotEmpty()) entries.filter { it.position >= position }.forEach { dao.updateEntry(it.copy(position = it.position + 1)) }
        val replacement = dao.insertEntry(old.copy(id = 0, exerciseId = exerciseId, position = position, planNote = ""))
        val completed = saved.mapNotNull { it.targetId }.toSet()
        database.trainingDao().entryTargets(entryId).filter { it.id !in completed }.forEach { target ->
            // Different movements/equipment do not share a safe working load.
            database.trainingDao().updateTarget(target.copy(entryId = replacement, weightValue = null, weightUnit = null,
                loadMode = LoadMode.UNKNOWN, rir = null, rpe = null))
        }
        if (saved.isEmpty()) dao.deleteEntry(entryId)
        dao.touchWorkout(old.workoutId, wallClock())
        replacement
    }

    suspend fun removeExercise(id: Long) = database.withTransaction { dao.entry(id)?.let { dao.touchWorkout(it.workoutId, wallClock()) }; dao.deleteEntry(id) }
    suspend fun reorderExercises(workoutId: Long, entryIds: List<Long>) = database.withTransaction {
        requireNotNull(dao.workout(workoutId)) { "Session no longer exists." }
        dao.touchWorkout(workoutId, wallClock())
        val entries = dao.workoutEntries(workoutId)
        require(entryIds.size == entries.size && entryIds.toSet().size == entryIds.size &&
            entryIds.toSet() == entries.map { it.id }.toSet()) {
            "The workout exercises changed. Close and reopen Reorder exercises to try again."
        }
        val byId = entries.associateBy { it.id }
        entryIds.forEachIndexed { position, id ->
            val entry = byId.getValue(id)
            if (entry.position != position) dao.updateEntry(entry.copy(position = position))
        }
    }
    suspend fun deleteWorkout(id: Long) = database.withTransaction {
        TrainingProgramRepository(database).discarded(id)
        dao.deleteWorkout(id)
    }

    suspend fun saveDetails(id: Long, title: String, notes: String) = database.withTransaction {
        require(title.length <= 200 && notes.length <= 10000) { "Title or notes are too long." }
        val workout = requireNotNull(dao.workout(id)) { "Session no longer exists." }
        dao.touchWorkout(id, wallClock())
        dao.updateWorkout(workout.copy(lastActionAt = if (!workout.isComplete && !workout.historicalDraft) wallClock() else workout.lastActionAt, title = title.trim(), notes = notes.trim()))
    }

    suspend fun finish(id: Long) = database.withTransaction {
        val workout = requireNotNull(dao.workout(id)) { "Session no longer exists." }
        require(!workout.historicalDraft) { "Use Save completed for this past-workout draft." }
        if (workout.activityType == "strength") require(dao.workoutEntries(id).any { dao.entrySets(it.id).isNotEmpty() }) { "Save at least one set before finishing." }
        database.trainingDao().timer()?.takeIf { it.workoutId == id }?.let { database.trainingDao().clearTimer() }
        if (!workout.isComplete) {
            val time = wallClock(); val anchor = workout.resumeStartedAt ?: workout.startedAt
            val end = time.takeIf { it >= maxOf(anchor, workout.lastActionAt ?: anchor) }
            val duration = end?.takeIf { workout.knownStart != null }?.let { if (workout.resumeStartedAt != null) workout.resumeBaseSeconds?.plus((it - anchor) / 1000.0) else (it - anchor) / 1000.0 }
            dao.updateWorkout(workout.copy(completedAt = end, finished = true, durationSeconds = duration, durationUnknown = duration == null,
                timingEstimated = workout.timingEstimated || end == null, autoFinishAcknowledged = true,
                timingNote = if (end == null) "Clock moved backwards; end/duration require review." else workout.timingNote))
        }
        TrainingProgramRepository(database).completeLinked(id)
    }

    suspend fun repeat(id: Long): Long = database.withTransaction {
        require(dao.active() == null) { "Finish or delete the unfinished workout before repeating a session." }
        val source = requireNotNull(dao.workout(id)) { "Session no longer exists." }
        require(source.isComplete) { "Only completed sessions can be repeated." }
        val newId = dao.insertWorkout(Workout(startedAt = wallClock(), lastActionAt = wallClock(), title = source.title))
        dao.workoutEntries(id).forEachIndexed { position, entry ->
            dao.insertEntry(WorkoutExercise(workoutId = newId, exerciseId = entry.exerciseId, position = position))
        }
        newId
    }

    suspend fun backup(): Backup = database.withTransaction {
        val imported = database.importedDao()
        Backup(exercises = dao.exercises(), workouts = dao.workouts(), entries = dao.entries(), sets = dao.sets(),
            imports = imported.imports(), importedWorkouts = imported.workouts(), importedSets = imported.sets(), bodyMeasurements = imported.body(), bodyProfile = database.bodyProfileDao().get(),
            runLinks = database.runDao().all(), healthSessions = database.healthDao().sessions(), healthSamples = database.healthDao().samples(),
            plannedWorkouts = database.planDao().plans(), plannedExercises = database.planDao().exercises(), handoffPreferences = database.planDao().preferences(),
            plannedSets = database.planDao().sets(), planRuns = database.planDao().runs(), runTargets = database.planDao().runTargets(), exerciseAliases = database.trainingDao().aliases(), exerciseMappings = database.trainingDao().mappings(),
            exerciseRedirects = database.trainingDao().redirects(), exerciseProgression = database.trainingDao().progression(), trainingPreferences = database.trainingDao().preferences(),
            loadProfiles=database.loadDao().profiles(),setLoadContexts=database.loadDao().contexts(),sessionLoadLocks=database.loadDao().locks(),
            programs = database.programDao().programs(), programDays = database.programDao().days(), programSessions = database.programDao().sessions(), programSteps = database.programDao().steps(),
            restTimer = database.trainingDao().timer()?.let { timer -> timer.copy(running = false, remainingMillis = restClock?.let { timer.recovered(it).remaining(it) } ?: timer.remainingMillis, anchorElapsed = 0) })
    }

    suspend fun restore(backup: Backup) {
        // Validate again at the mutation boundary, including programmatic callers.
        BackupCodec.validate(backup)
        database.withTransaction {
            database.loadDao().clearProfiles()
            database.programDao().clear()
            database.planDao().clearPlans()
            if (backup.version >= 5) database.planDao().clearPreferences()
            database.runDao().clear()
            database.healthDao().clear()
            database.importedDao().clear()
            dao.clearSets()
            dao.clearEntries()
            dao.clearWorkouts()
            dao.clearExercises()
            dao.insertExercises(backup.exercises)
            dao.insertWorkouts(backup.workouts)
            dao.insertEntries(backup.entries)
            val imported = database.importedDao()
            imported.insertImports(backup.imports)
            imported.insertWorkouts(backup.importedWorkouts)
            imported.insertSets(backup.importedSets)
            imported.insertBody(backup.bodyMeasurements)
            database.bodyProfileDao().clear()
            backup.bodyProfile?.let { database.bodyProfileDao().put(it) }
            backup.runLinks.forEach { database.runDao().put(it) }
            backup.healthSessions.forEach { database.healthDao().putSession(it) }
            database.healthDao().putSamples(backup.healthSamples)
            backup.plannedWorkouts.forEach { database.planDao().insert(it) }
            database.planDao().insertTargets(backup.plannedExercises)
            if (backup.version >= 6) {
                database.planDao().insertSets(backup.plannedSets)
                backup.planRuns.forEach { database.planDao().insertRun(it) }
                database.planDao().insertRunTargets(backup.runTargets)
            } else {
                database.planDao().insertSets(backup.plannedExercises.flatMap { exercise -> List(exercise.sets) { position ->
                    PlannedSet(plannedExerciseId = exercise.id, position = position, repsMin = exercise.repsMin, repsMax = exercise.repsMax,
                        weightValue = exercise.weightValue, weightUnit = exercise.weightUnit, restSeconds = null)
                } })
                // Earlier plans already linked to an actual workout keep their targets as a snapshot.
                backup.plannedWorkouts.filter { it.startedWorkoutId != null }.forEach { plan ->
                    database.planDao().insertRun(WorkoutPlanRun(plan.startedWorkoutId!!, plan.id, plan.title, plan.warmUp, plan.legacyGuidance))
                    backup.entries.filter { it.workoutId == plan.startedWorkoutId }.forEach { entry ->
                        val target = backup.plannedExercises.firstOrNull { it.planId == plan.id && it.exerciseId == entry.exerciseId }
                        if (target != null) {
                            dao.updateEntry(entry.copy(planNote = target.note))
                            database.planDao().insertRunTargets(List(target.sets) { position ->
                            WorkoutSetTarget(entryId = entry.id, position = position, repsMin = target.repsMin, repsMax = target.repsMax,
                                weightValue = target.weightValue, weightUnit = target.weightUnit, restSeconds = null)
                        })
                        }
                    }
                }
            }
            backup.programs.forEach { database.programDao().insert(it) }
            database.programDao().insertDays(backup.programDays)
            backup.programSessions.forEach { database.programDao().insertSession(it) }
            backup.programSteps.forEach { database.programDao().insertStep(it) }
            dao.insertSets(backup.sets)
            backup.loadProfiles.forEach{database.loadDao().putProfile(it)}
            backup.setLoadContexts.forEach{database.loadDao().putContext(it)}
            backup.sessionLoadLocks.forEach{database.loadDao().putLock(it)}
            val training = database.trainingDao()
            backup.exerciseAliases.forEach { training.putAlias(it) }; backup.exerciseMappings.forEach { training.putMapping(it) }
            backup.exerciseRedirects.forEach { training.putRedirect(it) }; backup.exerciseProgression.forEach { training.putProgression(it) }
            // A fresh database must not reuse an ID retired by a merge. The
            // restored survivors alone may have a lower AUTOINCREMENT sequence.
            backup.exerciseRedirects.maxOfOrNull { it.oldId }?.let { retiredId ->
                database.openHelper.writableDatabase.execSQL("UPDATE sqlite_sequence SET seq = max(seq, ?) WHERE name = 'exercises'", arrayOf(retiredId))
            }
            training.clearPreferences()
            backup.trainingPreferences?.let { training.putPreferences(it) }
            backup.restTimer?.let { training.putTimer(it.copy(token=java.util.UUID.randomUUID().toString(),running = false, bootCount = -1, anchorElapsed = 0)) }
            backup.handoffPreferences?.let { database.planDao().putPreferences(it) }
        }
    }
}
