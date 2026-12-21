package com.example.fitnotes

import android.app.Application
import android.net.Uri
import androidx.room.withTransaction
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.fitnotes.data.*
import com.example.fitnotes.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import android.content.Intent

data class ImportedData(val imports: List<HistoryImport> = emptyList(), val workouts: List<ImportedWorkoutDetail> = emptyList(), val body: List<BodyMeasurement> = emptyList(), val loading: Boolean = false)
data class AppData(val exercises: List<Exercise> = emptyList(), val workouts: List<WorkoutDetail> = emptyList(), val loading: Boolean = true,
    val imported: ImportedData = ImportedData(), val runLinks: List<RunLink> = emptyList(), val storageError: String? = null,
    val exerciseAliases: List<ExerciseAlias> = emptyList(), val exerciseMappings: List<ExerciseSourceMapping> = emptyList(), val exerciseRedirects: List<ExerciseRedirect> = emptyList()) {
    val active get() = workouts.firstOrNull { !it.workout.isComplete && !it.workout.historicalDraft }
    val history get() = workouts.filter { it.workout.isComplete }
        .sortedWith(compareByDescending<WorkoutDetail> { it.workout.completedAt }.thenByDescending { it.workout.id })
}
data class HandoffPreferenceState(val loading: Boolean = true, val value: HandoffPreferences = HandoffPreferences())

class FitNotesViewModel(application: Application) : AndroidViewModel(application) {
    private val catalogRepository=ProgramCatalogRepository(application)
    val catalog=MutableStateFlow<CatalogSnapshot?>(null)
    val catalogBusy=MutableStateFlow(false)
    val catalogError=MutableStateFlow<String?>(null)
    val catalogEntry=MutableStateFlow<CatalogEntry?>(null)
    val catalogProgram=MutableStateFlow<PortableProgram?>(null)
    private fun catalogTask(block:suspend()->Unit) {
        if(catalogBusy.value)return
        catalogBusy.value=true;catalogError.value=null
        viewModelScope.launch {
            try {block()} catch(e:Exception){if(e is kotlinx.coroutines.CancellationException)throw e;catalogError.value=if(e is java.io.IOException)"Can't reach the library. Check your connection and retry." else e.message ?: "Catalog unavailable. Try again later."}
            finally {catalogBusy.value=false}
        }
    }
    fun loadCatalog(){if(catalog.value==null)catalogTask{catalog.value=catalogRepository.load()}}
    fun refreshCatalog()=catalogTask{if(catalog.value==null)catalog.value=catalogRepository.load();catalog.value=catalogRepository.refresh()}
    fun openCatalogEntry(entry:CatalogEntry) {
        if(catalogBusy.value)return
        catalogEntry.value=entry;catalogProgram.value=null
        catalogTask{val snapshot=requireNotNull(catalog.value);catalogProgram.value=catalogRepository.program(entry,snapshot.manifest);catalog.value=snapshot.copy(available=snapshot.available+entry.id)}
    }
    fun catalogBack(){catalogEntry.value=null;catalogError.value=null}
    fun reviewCatalogProgram() {
        if(busy.value || catalogBusy.value)return
        val p=catalogProgram.value ?: return
        receiveProgramShare(p.json);previewProgram()
    }
    private val notices = Channel<String>(Channel.BUFFERED)
    private val database = FitDatabase.open(application)
    private val repository = WorkoutRepository(database,AndroidRestClock(application))
    private val workoutLifecycle = WorkoutLifecycleRepository(database)
    val pastDrafts = database.dao().observePastDrafts().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val workoutTimeError = MutableStateFlow<String?>(null)
    private var staleWorkoutJob: kotlinx.coroutines.Job? = null
    private val planRepository = WorkoutPlanRepository(database)
    private val programRepository = TrainingProgramRepository(database)
    private val programImporter = ProgramImportRepository(database)
    val coachPrompt = MutableStateFlow<String?>(null)
    val coachError = MutableStateFlow<String?>(null)
    val coachAdvice = MutableStateFlow<String?>(null)
    val coachImportMode = MutableStateFlow(false)
    val acceptCoachWeights = MutableStateFlow(false)
    fun prepareCoach(request: CoachRequest, ready: (String) -> Unit) = change(null, failure = { coachError.value = it }) {
        coachError.value = null
        val text = withContext(Dispatchers.Default) { CoachPrompt.prepare(data.value, request) }
        planRepository.savePreferences(request.preferences)
        coachPrompt.value = text
        ready(text)
    }
    fun previewCoach(text: String, ready: () -> Unit) = change(null, failure = { coachError.value = it }) {
        coachError.value = null; coachAdvice.value = null
        when(val response = withContext(Dispatchers.Default) { CoachResponse.parse(text) }) {
            is CoachResponse.Advice -> coachAdvice.value = response.text
            is CoachResponse.Plan -> {
                val current = data.value
                require(!current.loading && !current.imported.loading) { "Wait for training history to finish loading." }
                programImportDraft.value = withContext(Dispatchers.Default) {
                    PortableProgramParser.draft(response.definition, current.exercises, current.exerciseAliases,
                        incompatiblePlanExercises(current.exercises,current.workouts.flatMap{it.entries.map{e->e.entry}},current.workouts.flatMap{it.entries.flatMap{e->e.sets}},current.imported.workouts.flatMap{it.sets},canonicalImportedSetIds(current)))
                }
                programImportText.value = text; coachImportMode.value = true; acceptCoachWeights.value = false
                ready()
            }
        }
    }
    val programImportText = MutableStateFlow("")
    val programImportDraft = MutableStateFlow<ProgramImportDraft?>(null)
    val programImportError = MutableStateFlow<String?>(null)
    val programImportHelp = MutableStateFlow<String?>(null)
    val programImportSourceUrl = MutableStateFlow("")
    val duplicateProgramId = MutableStateFlow<String?>(null)
    val programImportRequestVersion = MutableStateFlow(0L)
    // Request production and consumption share the model's lifetime. Saving a
    // consumption counter in Compose could suppress request #1 after the OS
    // restores UI state but recreates the model with a fresh request sequence.
    private var consumedProgramImportRequest=0L
    fun consumeProgramImportRequest(version:Long):Boolean {
        if(version<=consumedProgramImportRequest || version>programImportRequestVersion.value)return false
        consumedProgramImportRequest=version
        return true
    }
    val programs = database.programDao().observe().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val programSessions = database.programDao().observeSessions().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val programError = MutableStateFlow<String?>(null)
    private val training = TrainingRepository(database)
    private val loadAdviceRepository=LoadAdviceRepository(database)
    val loadProfiles=database.loadDao().observeProfiles().stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val setLoadContexts=database.loadDao().observeContexts().stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val sessionLoadLocks=database.loadDao().observeLocks().stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val loadAdviceOpen=MutableStateFlow(false)
    val loadAdviceRows=MutableStateFlow<List<ReviewedLoadAdvice>>(emptyList())
    val loadAdviceError=MutableStateFlow<String?>(null)
    private var loadAdvicePlan:String?=null
    private var loadAdviceEntry:Long?=null
    private val identity = ExerciseIdentityRepository(database)
    val restController = RestTimerController(application, database)
    val restTimer = database.trainingDao().observeTimer().stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val bodyProfile = database.bodyProfileDao().observe().stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val trainingPreferences = database.trainingDao().observePreferences().map { it ?: TrainingPreferences() }.stateIn(viewModelScope, SharingStarted.Eagerly, TrainingPreferences())
    val progression = database.trainingDao().observeProgression().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val mergePreview = MutableStateFlow<ExerciseMergePreview?>(null)
    val trainingError = MutableStateFlow<String?>(null)
    val completionSummary = MutableStateFlow<String?>(null)
    val completionReady = MutableStateFlow(true)
    private val timerRecovery = viewModelScope.launch { try { database.trainingDao().observeTimer().collect { restController.sync() } } catch (error: Exception) { if (error is kotlinx.coroutines.CancellationException) throw error; notices.send("Unable to recover the rest timer. Saved training is retained.") } }
    val photoRepository = ProgressPhotoRepository(application, database)
    private val photoBackup = PhotoBackup(photoRepository, repository)
    val photos = photoRepository.photos.catch { notices.send("Unable to read progress photos. Restart the app to retry."); emit(emptyList()) }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val photoDrafts = MutableStateFlow<List<PhotoDraft>>(emptyList())
    val pendingPhotoRestore = MutableStateFlow<PhotoRestore?>(null)
    val plans = planRepository.plans.catch { notices.send("Unable to read planned workouts. Restart the app to retry."); emit(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val planRuns = database.planDao().observeRuns().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val handoffPreferences = planRepository.preferences.map { HandoffPreferenceState(false, it ?: HandoffPreferences()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, HandoffPreferenceState())
    val preparedHandoff = MutableStateFlow<PreparedHandoff?>(null)
    val handoffError = MutableStateFlow<String?>(null)
    var planFocusPosition: Int? = null
    val planImportText = MutableStateFlow("")
    val planEdit = MutableStateFlow<EditablePlan?>(null)
    val planImportError = MutableStateFlow<String?>(null)
    val duplicatePlanId = MutableStateFlow<String?>(null)
    private val photoRecovery = viewModelScope.launch {
        try { photoRepository.recover() }
        catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            notices.send("Unable to check progress photo storage. Restart the app to retry.")
        }
    }
    private val importer = HistoryImportRepository(database)
    private val runningRepository = RunningRepository(database)
    val runImport = MutableStateFlow(RunImportState())
    private var runningJob: kotlinx.coroutines.Job? = null
    fun cancelRunningImport() { runningJob?.cancel() }
    fun previewRunningHistory(months: Int?) {
        if (busy.value || runningJob?.isActive == true || android.os.Build.VERSION.SDK_INT < 28) return
        automaticHealthJob?.cancel()
        runImport.value = RunImportState(working = true, stage = "Reading runs…")
        runningJob = viewModelScope.launch {
            try {
                healthReadMutex.withLock {
                    val reader = HealthConnectReader(getApplication())
                    val access = reader.access()
                    require(access.exercise) { "Allow exercise access to preview runs." }
                    val coverage = if (access.history) "Extended history access is enabled. All available means records Garmin has written to Health Connect."
                        else "History is limited to 30 days before your first permission grant. Older Garmin runs may not have been written to Health Connect."
                    runImport.value = runImport.value.copy(coverage = coverage)
                    val end = java.time.Instant.now()
                    val start = months?.let { java.time.ZonedDateTime.now().minusMonths(it.toLong()).toInstant() }
                    val candidates = readRunningHistory({ reader.runningPage(start, end, it) }, { reader.enrich(it) }) { count ->
                        runImport.value = runImport.value.copy(stage = "Read $count runs…")
                    }
                    val snapshot = runningSnapshot(database); val existing = runningRecords(snapshot)
                    val known = healthImporter.known(); val knownKeys = known.filter { it.workoutId != null || it.importedWorkoutId != null }.map { it.key }.toSet()
                    val clientMatches = candidates.mapNotNull { c -> known.filter { it.originPackage==c.session.originPackage && !it.clientRecordId.isNullOrBlank() && it.clientRecordId==c.session.clientRecordId }.maxWithOrNull(compareBy<HealthSession>{it.clientRecordVersion}.thenBy{it.modifiedAt})?.let { c.session.key to it } }.toMap()
                    val presentRaw = knownKeys + clientMatches.filterValues { it.workoutId!=null || it.importedWorkoutId!=null }.keys
                    val ignored = known.filter { it.workoutId == null && it.importedWorkoutId == null }.map { it.key }.toSet() + snapshot.runLinks.filter { it.ignored }.map { it.sourceKey } + clientMatches.filterValues { source -> source.workoutId==null && source.importedWorkoutId==null || snapshot.runLinks.any { it.ignored && it.sourceKey==source.key } }.keys
                    val presentKeys = presentRaw - ignored
                    val matches = candidates.filter { it.session.key !in presentKeys && it.session.key !in ignored }.associate { c ->
                        c.session.key to potentialRunMatches(healthRun(HealthDetail(c.session, c.samples), "health:${c.session.key}", ""), existing)
                    }
                    runImport.value = RunImportState(preview = RunImportPreview(candidates, presentKeys, ignored, matches), coverage = coverage,
                        message = if (candidates.isEmpty()) "No accessible Garmin runs in this period." else "Review the preview, then import.")
                }
            } catch (error: Exception) {
                if (error !is kotlinx.coroutines.CancellationException) android.util.Log.w("RunningImport", "Foreground history read failed", error)
                val message = when(error) {
                    is kotlinx.coroutines.CancellationException -> "Import paused. Preview again to retry safely."
                    is SecurityException -> "Health Connect access changed. Review permissions, then try again."
                    is IllegalArgumentException -> "Allow exercise access and try the preview again."
                    else -> "Could not read runs. Wait a moment, then retry. Saved runs are unchanged."
                }
                runImport.value = runImport.value.copy(working = false, stage = "", message = message)
                if (error is kotlinx.coroutines.CancellationException) throw error
            }
        }
    }
    fun importRunningHistory(choices: Map<String, String>) {
        val preview = runImport.value.preview ?: return
        if (preview.matches.any { (key, values) -> values.isNotEmpty() && key !in choices }) return
        change(null, register = { runningJob = it }, failure = { runImport.value = runImport.value.copy(working = false, stage = "", message = it) }) {
            var added = 0; var present = 0; var linked = 0; var ignored = 0; var updated = 0
            runImport.value = runImport.value.copy(working = true, stage = "Importing runs…")
            try {
                if (choices.values.any { it != "separate" }) repairBackup()
                for (batch in preview.candidates.chunked(20)) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val outcomes = database.withTransaction { batch.map { runningRepository.import(it, choices[it.session.key]) } }
                    added += outcomes.count { it == "added" }; present += outcomes.count { it == "present" }; linked += outcomes.count { it == "linked" }; ignored += outcomes.count { it == "ignored" }; updated += outcomes.count { it == "updated" }
                    runImport.value = runImport.value.copy(stage = "Imported ${added + present + linked + ignored + updated} of ${preview.candidates.size} runs…")
                }
                val result = "Imported $added runs; $present already present." + (if (linked > 0) " $linked linked." else "") + (if (updated > 0) " $updated updated." else "") + (if (ignored > 0) " $ignored previously deleted." else "")
                runImport.value = runImport.value.copy(working = false, stage = "", preview = null, message = result)
            } catch (error: kotlinx.coroutines.CancellationException) {
                runImport.value = runImport.value.copy(working = false, stage = "", preview = null, message = "Import paused after $added new runs. Preview again to continue safely."); throw error
            }
        }
    }
    fun deleteRun(key: String, done: () -> Unit) = change("Run deleted from FitNotes.", done) { runningRepository.delete(key) }
    fun saveRun(key: String, title: String, notes: String, km: Double?, seconds: Double?, done: () -> Unit) = change(null, done) { runningRepository.save(key, title, notes, km, seconds) }
    fun keepRunsSeparate(a:String,b:String,done:()->Unit) = change("Runs kept separate.",done) { runningRepository.keepSeparate(a,b) }
    fun mergeRuns(source: String, target: String, done: () -> Unit) = change("Runs linked. A recovery backup is saved on this device.", done) { repairBackup(); runningRepository.merge(source, target) }
    private val healthImporter = HealthImportRepository(database)
    private var healthReadJob: kotlinx.coroutines.Job? = null
    private var automaticHealthJob: kotlinx.coroutines.Job? = null
    private val healthConnection = HealthSyncRuntime.connection(application)
    val healthConnectionState = healthConnection.first.state
    private val healthReadMutex = healthConnection.second
    private var healthForeground = false
    private var lastAutomaticRead = -60_000L
    val automaticHealthEnabled = healthConnectionState.map { it.settings.enabled }.stateIn(viewModelScope, SharingStarted.Eagerly, healthConnectionState.value.settings.enabled)
    val healthSyncing = healthConnectionState.map { it.working }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val healthSyncStatus = healthConnectionState.map { it.message }.stateIn(viewModelScope, SharingStarted.Eagerly, healthConnectionState.value.message)
    val healthReading = MutableStateFlow(false)
    val healthCandidates = MutableStateFlow<List<HealthCandidate>>(emptyList())
    val knownHealth = MutableStateFlow<List<HealthSession>>(emptyList())
    val healthMessage = MutableStateFlow("Choose a period, grant read permissions, then load a preview.")
    private val localData = combine(repository.exercises, repository.workouts) { exercises, workouts ->
        AppData(exercises, workouts, loading = false)
    }.transform { value ->
        // Reconcile before exposing a stale active timer, including after restore.
        if (workoutLifecycle.reconcile() == null) emit(value)
    }.flowOn(Dispatchers.IO).catch {
        notices.send("Unable to read workouts. Restart the app to retry.")
        emit(AppData(loading = false, storageError = "Unable to read workouts. Your database has not been reset. Close and reopen FitNotes after updating the app to retry."))
    }.stateIn(viewModelScope, SharingStarted.Eagerly, AppData())
    private val importedData = flow {
        emit(ImportedData(loading = true))
        // Load local sessions first: Room serializes relation read transactions.
        // A large original history must not get ahead of the resume query.
        localData.first { !it.loading }
        emitAll(combine(database.importedDao().observeImports(), database.importedDao().observeWorkouts(),
            database.importedDao().observeBody()) { sources, workouts, body -> ImportedData(sources, workouts, body) })
    }
    private val identities = combine(database.trainingDao().observeAliases(),database.trainingDao().observeMappings(),database.trainingDao().observeRedirects()) { aliases,mappings,redirects -> Triple(aliases,mappings,redirects) }
    val data = combine(localData, importedData, identities, database.runDao().observe()) { local, imported, identity, runLinks ->
        local.copy(imported = imported,runLinks=runLinks,exerciseAliases=identity.first,exerciseMappings=identity.second,exerciseRedirects=identity.third)
    }.catch {
        notices.send("Unable to read workouts. Restart the app to retry.")
        emit(AppData(loading = false, storageError = "Unable to read workouts. Your database has not been reset. Close and reopen FitNotes after updating the app to retry."))
    }.stateIn(viewModelScope, SharingStarted.Eagerly, AppData())
    val busy = MutableStateFlow(false)
    val notebook = com.example.fitnotes.ui.notebookProjections(data, pastDrafts)
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.example.fitnotes.ui.NotebookProjection())
    val pendingRestore = MutableStateFlow<Backup?>(null)
    private val systemBackup = SystemBackupStore(application)
    private var restoringSystemBackup = false
    private var offeredSystemBackup = false
    val pendingImport = MutableStateFlow<HistoryDocument?>(null)
    val previouslyImported = MutableStateFlow<HistoryImport?>(null)
    val messages = notices.receiveAsFlow()
    private val deletedNotices=Channel<DeletedSetUndo>(Channel.BUFFERED)
    val deletedSets=deletedNotices.receiveAsFlow()
    data class DeletedSetUndo(val local:WorkoutSet?=null,val imported:ImportedSet?=null)
    fun undoDeletedSet(value:DeletedSetUndo)=change(null){
        value.local?.let{repository.restoreDeletedSet(it)}
        value.imported?.let{importer.restoreDeletedRecord(it)}
    }

    private val historyRepair = viewModelScope.launch {
        data.first { !it.loading && !it.imported.loading && it.storageError==null }
        try {
            val count=importer.repairExactDuplicates { repairBackup() }
            if(count>0)notices.send("Repeated imports combined. A recovery backup is saved on this device.")
        } catch(error:Exception) {
            if(error is kotlinx.coroutines.CancellationException)throw error
            notices.send("Repeated imports need review in Settings. Saved records were retained.")
        }
    }

    // Set writes share ordering with Finish, Delete and other user mutations,
    // but do not enter the app-wide busy state while Room commits the result.
    private val userWrites = Mutex()
    private val loggerPreviewState = MutableStateFlow<Map<String, LoggerSavePreview>>(emptyMap())
    internal val loggerPreviews = loggerPreviewState.asStateFlow()

    private fun enqueueLoggerSet(token: String, preview: LoggerSavePreview, afterCommit: () -> Unit = {},
        write: suspend () -> String): Boolean {
        if (busy.value || token in loggerPreviewState.value) return false
        val admittedAt = android.os.SystemClock.elapsedRealtime()
        loggerPreviewState.update { it + (token to preview) }
        viewModelScope.launch {
            try {
                val savedKey = userWrites.withLock { write() }
                val committed = preview.copy(committedKey = savedKey)
                loggerPreviewState.update { it + (token to committed) }
                afterCommit()
                // Room invalidation and the derived notebook snapshot can lag the
                // commit. Keep the preview until that snapshot catches up.
                withTimeoutOrNull(10_000) {
                    notebook.first { projection ->
                        val session = projection.editingSessions.firstOrNull { it.key == preview.sessionKey }
                        val exercise = session?.exercises?.firstOrNull { it.key == preview.exerciseKey }
                        exercise == null || committed.isObserved(exercise.sets)
                    }
                }
                // A fast commit must not turn an ordinary double-tap into two sets.
                if (preview.previousKey == null && preview.row.local?.targetId == null)
                    delay((250L - (android.os.SystemClock.elapsedRealtime() - admittedAt)).coerceAtLeast(0L))
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                notices.send("Set not saved. " + (error.message ?: "Please try again."))
            } finally {
                loggerPreviewState.update { it - token }
            }
        }
        return true
    }

    internal fun saveLoggerSet(session: NotebookSession, exercise: NotebookExercise, old: NotebookSet?,
        weight: String, reps: String, mode: String, distance: String, unit: String, seconds: String,
        comment: String, cardio: Boolean): Boolean {
        val entryId = exercise.entryId
        val row = when {
            cardio -> cardioLoggerPreview(entryId, old, distance, unit, seconds, comment)
            entryId != null -> strengthLoggerPreview(entryId, old, weight, reps, comment, mode)
            else -> {
                require(comment.length <= 10000) { "Comment is too long." }
                val values = InputRules.parseSet(if (weight.isBlank()) "0" else weight, reps)
                NotebookSet(old?.key ?: "pending-imported-set", values.weightKg.takeIf { weight.isNotBlank() },
                    values.reps, null, null, null, comment)
            }
        }
        val token = "${session.key}/${exercise.key}/${old?.key ?: "new"}"
        return enqueueLoggerSet(token, LoggerSavePreview(session.key, exercise.key, row, old?.key,
            baselineKeys = exercise.sets.mapTo(mutableSetOf()) { it.key })) {
            if (entryId != null) {
                val savedId = if (cardio) repository.saveCardio(entryId, distance, unit, seconds, comment, old?.local?.id)
                else repository.saveSet(entryId, weight, reps, old?.local?.id, comment, loadMode = mode,
                    isWarmUp = old?.local?.isWarmUp)
                "set:$savedId"
            } else {
                val workoutId = requireNotNull(session.imported).workout.id
                val recordId = old?.imported?.id
                val storedWeight = if (cardio) "" else weight.trim().replace(',', '.')
                val storedReps = if (cardio) "" else reps
                val storedDistance = if (cardio) distance.trim().replace(',', '.') else ""
                val storedSeconds = if (cardio) seconds.trim().replace(',', '.') else ""
                if (recordId == null) importer.addRecord(workoutId, exercise.sourceName ?: exercise.name,
                    exercise.category, storedWeight, storedReps, storedDistance, unit, storedSeconds, comment)
                else {
                    importer.updateRecord(recordId, storedWeight, storedReps, storedDistance, unit, storedSeconds, comment)
                    recordId
                }
            }
        }
    }

    internal fun completeLoggerTarget(sessionKey: String, exerciseKey: String, target: WorkoutSetTarget,
        weight: String, reps: String, afterCommit: () -> Unit) {
        if (!completionReady.value) return
        try {
            val row = strengthLoggerPreview(target.entryId, null, weight, reps, "", target.loadMode, target.id)
            enqueueLoggerSet("target:${target.id}", LoggerSavePreview(sessionKey, exerciseKey, row), afterCommit) {
                val created = training.complete(target.id, weight, reps, "", target.loadMode)
                val id = requireNotNull(database.trainingDao().result(target.id)) { "Set could not be read." }.id
                if (created) try {
                    restController.afterCompletion(target.id)
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    notices.trySend("Set saved, but the rest timer couldn’t start.")
                }
                "set:$id"
            }
        } catch (error: IllegalArgumentException) {
            notices.trySend(error.message ?: "Check the set values.")
        }
    }

    private fun change(success: String?, done: () -> Unit = {}, register: ((kotlinx.coroutines.Job) -> Unit)? = null,
        failure: ((String) -> Unit)? = null, block: suspend () -> Unit) {
        if (busy.value) return
        // SDK reads and background sync use a separate state/lock; a set save
        // must neither cancel those reads nor wait for them.
        // Set synchronously so repeated taps cannot enqueue duplicate writes.
        busy.value = true
        val job = viewModelScope.launch {
            try {
                userWrites.withLock { block() }
                done()
                if (success != null) notices.send(success)
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                val message = error.message ?: "Could not save. Please try again."
                if (failure != null) failure(message) else notices.send(message)
            } finally {
                busy.value = false
            }
        }
        register?.invoke(job)
    }

    fun reviewPlanWeights(id:String) { if(busy.value)return;loadAdvicePlan=id;loadAdviceEntry=null;loadAdviceRows.value=emptyList();loadAdviceOpen.value=true;refreshLoadAdvice() }
    fun reviewProgramWeights(programId:String,stepId:String)=change(null,failure={programError.value=it}) {
        loadAdvicePlan=programRepository.editableOccurrence(programId,stepId);loadAdviceEntry=null
        loadAdviceRows.value=emptyList();loadAdviceOpen.value=true;readLoadAdvice()
    }
    fun reviewEntryWeights(id:Long) { if(busy.value)return;loadAdviceEntry=id;loadAdvicePlan=null;loadAdviceRows.value=emptyList();loadAdviceOpen.value=true;refreshLoadAdvice() }
    private suspend fun readLoadAdvice(){loadAdviceRows.value=withContext(Dispatchers.Default){loadAdvicePlan?.let{loadAdviceRepository.plan(it)} ?: loadAdviceEntry?.let{listOf(loadAdviceRepository.entry(it))}.orEmpty()}}
    fun refreshLoadAdvice()=change(null,failure={loadAdviceError.value=it}) {loadAdviceError.value=null;readLoadAdvice()}
    fun closeLoadAdvice(){if(!busy.value){loadAdviceOpen.value=false;loadAdviceError.value=null}}
    fun useSuggestedLoads(value:ReviewedLoadAdvice,lock:Boolean)=change("Target weights updated. No performed sets saved.",failure={loadAdviceError.value=it}) {loadAdviceError.value=null;withContext(Dispatchers.Default){loadAdviceRepository.use(value,lock)};readLoadAdvice()}
    fun changeTargetLoads(value:ReviewedLoadAdvice,weight:String,mode:String,lock:Boolean,done:()->Unit)=change("Target weights changed.",done,failure={loadAdviceError.value=it}) {loadAdviceError.value=null;withContext(Dispatchers.Default){loadAdviceRepository.change(value,weight,mode,lock)};readLoadAdvice()}
    fun saveLoadProfile(value:LoadProfile,done:()->Unit)=change(null,done,failure={loadAdviceError.value=it}) {loadAdviceError.value=null;loadAdviceRepository.saveProfile(value);readLoadAdvice()}
    fun selectLoadProfile(id:String,done:()->Unit={})=change(null,done,failure={loadAdviceError.value=it}) {loadAdviceError.value=null;loadAdviceRepository.selectProfile(id);readLoadAdvice()}
    fun lockSessionLoads(entryId:Long,locked:Boolean)=change(null,failure={loadAdviceError.value=it}) {loadAdviceError.value=null;loadAdviceRepository.lock(entryId,locked);readLoadAdvice()}
    fun applyPlanProgression(planId: String) = reviewPlanWeights(planId)
    fun completeTarget(id: Long, weight: String, reps: String, note: String, mode: String, done: () -> Unit,actualRir:String?=null,actualRpe:String?=null) {
        if(busy.value||!completionReady.value)return
        change(null, done) { if (training.complete(id,weight,reps,note,mode,actualRir,actualRpe)) restController.afterCompletion(id) }
    }
    fun skipTarget(id: Long, skipped: Boolean) = change(null) { training.skip(id,skipped) }
    fun undoTarget(id: Long) = change(null) { training.undo(id);restController.sync() }
    fun applyRemainingWeight(entryId: Long, weight: String) = change(null) { training.applyWeight(entryId,WorkoutPlanParser.parseWeight(weight)) }
    fun addRunTarget(entryId: Long) = change(null) { training.addTarget(entryId) }
    fun moveRunTarget(id: Long, direction: Int) = change(null) { training.moveTarget(id,direction) }
    fun restAction(token: String, action: String) = change(null) { restController.action(token,action) }
    fun restFinished(token: String) { viewModelScope.launch { restController.action(token,"expire") } }
    fun startRest(workoutId: Long, seconds: Int, targetId: Long? = null) = change(null) { restController.start(workoutId,seconds,targetId) }
    fun saveTrainingPreferences(value: TrainingPreferences) = change(null) { training.preferences(value);restController.sync() }
    fun saveProgression(value: ExerciseProgression) = change(null,failure={trainingError.value=it}) { trainingError.value=null;training.progression(value) }
    fun addAlias(exerciseId: Long, name: String, done: () -> Unit = {}) = change(null,done,failure={trainingError.value=it}) { trainingError.value=null;identity.addAlias(exerciseId,name) }
    fun removeAlias(id: Long) = change(null) { identity.removeAlias(id) }
    fun mapExerciseSource(value: ExerciseSourceMapping) = change(null,failure={trainingError.value=it}) { trainingError.value=null;identity.mapSource(value) }
    fun previewExerciseMerge(survivor: Long, removed: Long) = change(null,failure={trainingError.value=it}) { trainingError.value=null;mergePreview.value=identity.preview(survivor,removed) }
    fun confirmExerciseMerge() = change("Exercises merged. A recovery backup is saved on this device.",failure={trainingError.value=it}) { repairBackup();identity.merge(requireNotNull(mergePreview.value));mergePreview.value=null }

    fun start() = change("Session ready.") { repository.start() }
    private suspend fun captureFavouritePreferences() {
        val favourites=getApplication<Application>().getSharedPreferences("appearance",android.content.Context.MODE_PRIVATE).getStringSet("favourite_exercises",emptySet())!!.toList().sorted()
        val prefs=database.trainingDao().preferences() ?: TrainingPreferences()
        database.trainingDao().putPreferences(prefs.copy(favouriteKeys=org.json.JSONArray(favourites).toString()))
    }
    fun prepareHandoff(request: HandoffRequest) = change(null, failure = { handoffError.value = it }) {
        handoffError.value = null
        val prepared = withContext(Dispatchers.Default) { ChatGptHandoff.prepare(data.value, photos.value, request) }
        planRepository.savePreferences(request.preferences.copy(lastTargetDate = request.targetDate))
        preparedHandoff.value = prepared
    }
    fun cancelHandoff() { if (!busy.value) { preparedHandoff.value = null; handoffError.value = null } }
    fun shareHandoff(onIntent: (Intent) -> Unit) = change(null, failure = { handoffError.value = it }) {
        val prepared = preparedHandoff.value ?: return@change
        onIntent(HandoffShare(getApplication(), photoRepository).intent(prepared))
    }
    fun exportHandoff(uri: Uri) = change("Complete prompt exported.", failure = { handoffError.value = it }) {
        val prepared = preparedHandoff.value ?: return@change
        withContext(Dispatchers.IO) {
            requireNotNull(getApplication<Application>().contentResolver.openOutputStream(uri, "wt")) { "Cannot open the selected export destination." }
                .bufferedWriter(Charsets.UTF_8).use { it.write(prepared.fullText) }
        }
    }
    fun planFromSession(session: com.example.fitnotes.ui.NotebookSession) {
        val preview=planFromCompletedSession(session,planRuns.value.flatMap{it.exercises}.flatMap{it.targets})
        planImportError.value = null
        planEdit.value=preview.spec.editable(preview.resolutions)
    }

    fun newPlan() {
        planImportError.value = null
        planEdit.value = com.example.fitnotes.data.PlanSpec("New workout", "", 0, "", emptyList(), planFingerprint(java.util.UUID.randomUUID().toString())).editable(emptyList())
    }
    val openedPlanReview=MutableStateFlow(false)
    private val openedPlanHashes=mutableSetOf<String>()
    fun openPlanFile(uri:Uri)=change(null,failure={planImportError.value="Cannot open this plan. Use a current FitNotes plan file.";openedPlanReview.value=true}) {
        require(uri.scheme in setOf("content","file")){"Unsupported plan location."}
        data.first{!it.loading&&!it.imported.loading}
        val text=withContext(Dispatchers.IO){readUtf8(uri,WorkoutPlanParser.MAX_INPUT)}
        val hash=planFingerprint(text)
        if(hash in openedPlanHashes)return@change
        preparePlan(text,"")
        openedPlanHashes.add(hash)
        planImportText.value=text
        openedPlanReview.value=true
    }
    fun exportPlan(uri:Uri,id:String)=change("Plan exported.") {
        val plan=requireNotNull(database.planDao().detail(id)){"Plan no longer exists."}
        val text=WorkoutPlanFormat.encode(plan.spec)
        withContext(Dispatchers.IO){requireNotNull(getApplication<Application>().contentResolver.openOutputStream(uri,"wt")).bufferedWriter(Charsets.UTF_8).use{it.write(text)}}
    }
    fun previewPlan(fallbackDate:String)=change(null,failure={planImportError.value=it}){preparePlan(planImportText.value,fallbackDate)}
    private suspend fun preparePlan(raw:String,fallbackDate:String) {
        planImportError.value = null
        val data = data.value
        require(!data.loading && !data.imported.loading && data.storageError == null) { "Wait for the full exercise catalogue to load." }
        val spec = withContext(Dispatchers.Default) { WorkoutPlanParser.parse(raw, fallbackDate) }
        val incompatible = incompatiblePlanExercises(data.exercises, data.workouts.flatMap { it.entries.map { e -> e.entry } },
            data.workouts.flatMap { it.entries.flatMap { e -> e.sets } }, data.imported.workouts.flatMap { it.sets },canonicalImportedSetIds(data))
        planEdit.value = spec.editable(spec.exercises.map { p ->
            val match = matchPlanExercise(p.name, data.exercises, incompatible, aliasMap(data.exerciseAliases))
            ResolvedPlanExercise(p, match.candidates.singleOrNull()?.id?.takeIf { match.kind in setOf(ExerciseMatchKind.EXACT, ExerciseMatchKind.ALIAS) })
        })
    }
    fun savePlan(allowDuplicate: Boolean = false, onSaved: (String) -> Unit) = change(null, failure = { planImportError.value = it }) {
        planImportError.value = null
        val edit = planEdit.value ?: return@change
        val preview = edit.validated()
        when (val result = planRepository.save(preview, allowDuplicate, edit.editingId, edit.recoveryWorkoutId)) {
            is PlanSaveResult.Saved -> { planEdit.value = null; duplicatePlanId.value = null; planImportText.value = ""; onSaved(result.id) }
            is PlanSaveResult.Duplicate -> duplicatePlanId.value = result.id
        }
    }
    fun cancelPlanImport() { if (!busy.value) { planEdit.value = null; planImportText.value = ""; planImportError.value = null; duplicatePlanId.value = null } }
    fun editSavedPlan(id: String, done: () -> Unit) = change(null, failure = { planImportError.value = it }) {
        val detail = requireNotNull(database.planDao().detail(id)) { "Plan no longer exists." }
        planImportError.value = null
        planEdit.value = detail.spec.editable(detail.ordered.map { ResolvedPlanExercise(it.prescription, it.exercise.id, supersetGroup = it.target.supersetGroup) }, editingId = id)
        done()
    }
    fun recoverEmptySuggestion(id: Long, done: () -> Unit) = change(null, failure = { planImportError.value = it }) {
        val preview = planRepository.recoveryPreview(id)
        planImportError.value = null
        planEdit.value = preview.spec.editable(preview.resolutions, recoveryId = id)
        done()
    }
    fun saveRunSuggestion(id: Long, edit: EditableTarget, name: String, done: () -> Unit) = change(null, failure = { planImportError.value = it }) {
        planRepository.updateRunTarget(id, edit.validated(name)); done()
    }
    fun receiveProgramShare(text: String) {
        if(busy.value){notices.trySend("Finish the current save, then share the program again.");return}
        cancelProgramImportState()
        if(text.toByteArray(Charsets.UTF_8).size>PortableProgramParser.MAX_INPUT) { programImportError.value="Shared program exceeds 256 KB. Paste a shorter definition.";programImportRequestVersion.value+=1;return }
        programImportDraft.value=null;duplicateProgramId.value=null;programImportError.value=null
        if(text.trim().startsWith("http") && PortableProgramParser.validUrl(text.trim())) {
            programImportSourceUrl.value=text.trim();programImportText.value="";programImportHelp.value="This importer does not fetch webpages. Convert the linked routine to program JSON with your chosen tool, then paste it here. The link is retained as source; nothing is uploaded."
        } else { programImportText.value=text;programImportHelp.value=null;programImportSourceUrl.value="" }
        programImportRequestVersion.value+=1
    }
    fun receiveProgramFileShare(uri:Uri) {
        if(busy.value){notices.trySend("Finish the current save, then share the program again.");return}
        cancelProgramImportState()
        if(uri.scheme!="content")programImportError.value="Share a file through an Android content provider, or use Choose PDF / file."
        else readProgramFile(uri)
        programImportRequestVersion.value+=1
    }
    fun previewProgram() = change(null,failure={programImportError.value=it}) {
        programImportError.value=null;val current=data.value
        require(!current.loading && !current.imported.loading && current.storageError==null) { "Wait for the exercise catalogue to load." }
        val parsed=withContext(Dispatchers.Default) { PortableProgramParser.parse(programImportText.value) }
        val source=programImportSourceUrl.value
        val definition=if(source.isBlank())parsed else {
            require(PortableProgramParser.validUrl(source)) { "Check the source URL." }
            val root=parsed.document;val metadata=root.getJSONObject("source")
            require(metadata.optString("url").isBlank() || metadata.optString("url")==source) { "The pasted source URL differs from the selected link. Clear or correct the link before previewing." }
            metadata.put("url",source);PortableProgramParser.parse(root.toString())
        }
        val incompatible=incompatiblePlanExercises(current.exercises,current.workouts.flatMap{it.entries.map{e->e.entry}},current.workouts.flatMap{it.entries.flatMap{e->e.sets}},current.imported.workouts.flatMap{it.sets},canonicalImportedSetIds(current))
        programImportDraft.value=withContext(Dispatchers.Default) { PortableProgramParser.draft(definition,current.exercises,current.exerciseAliases,incompatible) }
    }
    fun readProgramFile(uri: Uri) = change(null,failure={programImportError.value=it}) {
        programImportError.value=null
        val resolver=getApplication<Application>().contentResolver
        val pdf=withContext(Dispatchers.IO) {
            resolver.getType(uri)=="application/pdf" || requireNotNull(resolver.openInputStream(uri)).use{input->
                val head=ByteArray(5);var length=0
                while(length<head.size){val count=input.read(head,length,head.size-length);if(count<=0)break;length+=count}
                length==5 && head.toString(Charsets.US_ASCII)=="%PDF-"
            }
        }
        if(pdf) programImportHelp.value="PDF text extraction is not supported by this offline importer. Convert this PDF to program JSON using your chosen tool, then Paste. The PDF is not uploaded or stored and training is unchanged."
        else {
            val text=withContext(Dispatchers.IO){readUtf8(uri,PortableProgramParser.MAX_INPUT)}
            programImportText.value=text;programImportDraft.value=null;duplicateProgramId.value=null;programImportHelp.value="Text/JSON file loaded. Preview and resolve exercises before saving."
        }
    }
    fun saveImportedProgram(allowDuplicate:Boolean=false,done:(String)->Unit)=change(null,failure={programImportError.value=it}) {
        programImportError.value=null
        val original=requireNotNull(programImportDraft.value)
        val draft=if(coachImportMode.value && !acceptCoachWeights.value) original.copy(days=original.days.map { day -> day.copy(plan=day.plan.copy(exercises=day.plan.exercises.map { e -> e.copy(targets=e.targets.map { t -> t.copy(weight=if(t.weight=="bodyweight")t.weight else "") }) })) }) else original
        when(val result=withContext(Dispatchers.Default) { programImporter.save(draft,allowDuplicate,flexible=true,activate=coachImportMode.value) }) {
            is ProgramImportResult.Duplicate->duplicateProgramId.value=result.id
            is ProgramImportResult.Saved->{done(result.id);cancelProgramImportState();notices.send("Program saved. Targets are separate from performed training.")}
        }
    }
    private fun cancelProgramImportState() { coachImportMode.value=false;acceptCoachWeights.value=false; programImportText.value="";programImportDraft.value=null;programImportError.value=null;programImportHelp.value=null;duplicateProgramId.value=null;programImportSourceUrl.value="" }
    fun cancelProgramImport() { if(!busy.value)cancelProgramImportState() }
    fun editProgramIdentity(id:String,title:String,description:String,done:()->Unit)=change(null,done,failure={programError.value=it}) { programError.value=null;programImporter.editIdentity(id,title,description) }
    fun deleteTemplate(id: String, done: () -> Unit) = change("Template deleted.", done, failure = { programError.value = it }) { programError.value = null; planRepository.delete(id) }
    fun renameTemplate(id: String, title: String, done: () -> Unit) = change(null, done, failure = { programError.value = it }) { programError.value = null; planRepository.rename(id, title) }
    fun archiveTemplate(id: String, archived: Boolean) = change(null, failure = { programError.value = it }) { programError.value = null; planRepository.archive(id, archived) }
    fun pinTemplate(id: String, pinned: Boolean) = change(null, failure = { programError.value = it }) { programError.value = null; planRepository.pin(id, pinned) }
    fun duplicateTemplate(id: String) = change("Template copied.", failure = { programError.value = it }) { programError.value = null; planRepository.duplicate(id) }
    fun createProgram(title: String, weeks: Int, days: List<String>, done: () -> Unit) = change("Program saved.", done, failure = { programError.value = it }) { programError.value = null; programRepository.create(title, weeks, days, flexible=true) }
    fun activateProgram(id: String) = change(null, failure = { programError.value = it }) { programError.value = null; programRepository.activate(id) }
    fun pauseProgram(id: String) = change(null, failure = { programError.value = it }) { programError.value = null; programRepository.pause(id) }
    fun postponeProgram(id: String, date: String) = change(null, failure = { programError.value = it }) { programError.value = null; programRepository.postpone(id, date) }
    fun skipProgramDay(id: String) = change("Day skipped; no workout marked completed.", failure = { programError.value = it }) { programError.value = null; programRepository.skip(id) }
    fun enableProgramQueue(id:String)=change("Flexible queue enabled. Future sessions complete when you finish their linked workout.",failure={programError.value=it}) { programRepository.enableQueue(id) }
    fun moveProgramSession(programId:String,id:String,destination:Int)=change("Queue updated. Assigned dates kept.",failure={programError.value=it}) { programError.value=null;programRepository.move(programId,id,destination) }
    fun doProgramLater(programId:String,id:String)=change(null,failure={programError.value=it}) {
        programError.value=null
        val date=database.programDao().step(id)?.scheduledDate.orEmpty()
        programRepository.doLater(programId,id)
        notices.send(if(date.isBlank())"Moved to end." else "Moved to end. Date stays $date.")
    }
    fun skipProgramSession(programId:String,id:String)=change("Session skipped. Restore is available in My Program.",failure={programError.value=it}) { programError.value=null;programRepository.skipOccurrence(programId,id) }
    fun restoreProgramSession(programId:String,id:String)=change("Session restored at its queue position. Resume the program if it was completed.",failure={programError.value=it}) { programError.value=null;programRepository.restoreOccurrence(programId,id) }
    fun scheduleProgramSession(programId:String,id:String,date:String,done:()->Unit)=change("Scheduled date saved. Queue order is unchanged.",done,failure={programError.value=it}) { programError.value=null;programRepository.schedule(programId,id,date) }
    fun startProgramSession(programId:String,id:String,done:(Long)->Unit)=change(null,failure={programError.value=it}) { programError.value=null;done(programRepository.startOccurrence(programId,id)) }
    fun editProgramSession(programId:String,id:String,future:Boolean=false,done:(String)->Unit)=change(null,failure={programError.value=it}) { programError.value=null
        val planId=programRepository.editableOccurrence(programId,id,future)
        val detail=requireNotNull(database.planDao().detail(planId))
        if(detail.plan.activityType=="strength")planEdit.value=detail.spec.editable(detail.ordered.map{ResolvedPlanExercise(it.prescription,it.exercise.id,supersetGroup=it.target.supersetGroup)},editingId=planId)
        done(planId) }
    fun linkProgramRun(programId:String,id:String,workoutId:Long,done:()->Unit)=change("Recorded run linked; session completed.",done,failure={programError.value=it}) { programError.value=null;programRepository.linkRun(programId,id,workoutId) }
    fun saveRunningPlan(id:String,title:String,notes:String,date:String,run:RunningPrescription,done:()->Unit)=change("Running prescription saved.",done,failure={programError.value=it}) {
        programError.value=null
        withContext(Dispatchers.Default) {
            database.withTransaction {
                RunningPrescription.parse(run.json())
                WorkoutPlanParser.validate(PlanSpec(title,date,run.durationMinutes ?: 0,notes,emptyList(),planFingerprint(id),legacyGuidance="Running prescription"))
                val old=requireNotNull(database.planDao().detail(id)).plan
                require(old.activityType=="running")
                database.planDao().updatePlan(old.copy(title=title.trim(),notes=notes,scheduledDate=date,durationMinutes=run.durationMinutes ?: 0,runningJson=run.json().toString()))
            }
        }
    }
    fun completeProgramDay(id: String, workoutId: Long) = change("Program day completed.", failure = { programError.value = it }) { programError.value = null; programRepository.complete(id, workoutId) }
    fun startProgramDay(id: String, done: (Long) -> Unit) = change(null, failure = { programError.value = it }) { programError.value = null; done(programRepository.start(id)) }
    fun startPlan(id: String, onReady: (Long) -> Unit) = change("Workout started.", failure = { planImportError.value = it }) { planImportError.value = null; val occurrence=programs.value.filter{it.program.flexibleQueue && it.program.status=="active"}.flatMap{it.queue}.firstOrNull{it.step.planId==id && it.step.action in setOf("pending","in_progress")}
        val workout = if(occurrence!=null)programRepository.startOccurrence(occurrence.step.programId,occurrence.step.id) else planRepository.start(id); planEdit.value = null; planImportText.value = ""; duplicatePlanId.value = null; onReady(workout) }
    fun duplicatePlan(id: String, done: (String) -> Unit) = change(null,failure={planImportError.value=it}) {
        val plan=requireNotNull(database.planDao().detail(id))
        val spec=plan.spec.copy(title=plan.plan.title+" copy",fingerprint=planFingerprint(java.util.UUID.randomUUID().toString()))
        val preview=PlanPreview(spec,plan.ordered.map{ResolvedPlanExercise(it.prescription,it.exercise.id,supersetGroup=it.target.supersetGroup)})
        val result=planRepository.save(preview,true,null,null)
        if(result is PlanSaveResult.Saved)done(result.id)
    }
    fun deletePlan(id: String, done: () -> Unit) = change("Plan deleted.", done, failure = { planImportError.value = it }) { planImportError.value = null; planRepository.delete(id) }
    fun addExercise(workoutId: Long, exerciseId: Long, done: () -> Unit) =
        change("Exercise added.", done) { repository.addExercise(workoutId, exerciseId) }
    fun reorderExercises(workoutId: Long, entryIds: List<Long>, done: () -> Unit, failure: (String) -> Unit) =
        change("Exercise order saved.", done, failure = failure) { repository.reorderExercises(workoutId, entryIds) }
    fun addExercises(workoutId: Long, ids: List<Long>, done: () -> Unit) =
        change("Exercises added.", done) { repository.addExercises(workoutId, ids) }
    fun createExercise(workoutId: Long, name: String, done: () -> Unit) =
        change("Exercise added.", done) { repository.createExercise(workoutId, name) }
    fun saveSet(entryId: Long, weight: String, reps: String, setId: Long? = null, done: () -> Unit = {}) =
        change("Set saved.", done) { repository.saveSet(entryId, weight, reps, setId) }
    fun duplicateSet(id: Long, done: () -> Unit = {}) = change(null, done) { repository.duplicateSet(id) }
    fun deleteSet(id: Long, done: () -> Unit = {}) = change(null, done) { deletedNotices.send(DeletedSetUndo(local=repository.deleteSet(id))) }
    fun saveExerciseNote(entryId:Long,note:String,done:()->Unit)=change(null,done){repository.saveExerciseNote(entryId,note)}
    fun swapExercise(entryId: Long, exerciseId: Long, onReady: (Long) -> Unit) = change(null) {
        val replacement = repository.swapExercise(entryId, exerciseId)
        notebook.first { it.editingSessions.any { session -> session.exercises.any { exercise -> exercise.entryId == replacement } } }
        onReady(replacement)
    }
    fun removeExercise(id: Long, done: () -> Unit) = change("Exercise removed.", done) { repository.removeExercise(id) }
    fun saveDetails(id: Long, title: String, notes: String) = change("Session details saved.") { repository.saveDetails(id, title, notes) }
    fun finish(id: Long, done: () -> Unit) = change("Session finished.", done) {
        repository.finish(id); restController.sync()
        val updated=repository.database.dao().workout(id)!!
        val entries=database.dao().workoutEntries(id).map{entry->EntryDetail(entry,database.dao().exercise(entry.exerciseId)!!,database.dao().entrySets(entry.id))}
        val fresh=WorkoutDetail(updated,entries,data.value.workouts.firstOrNull{it.workout.id==id}?.health.orEmpty())
        val all=withContext(Dispatchers.Default){observations(data.value.copy(workouts=data.value.workouts.filter{it.workout.id!=id}+fresh))}
        val current=all.firstOrNull{it.id=="local:$id"}
        if(current!=null) {
            completionSummary.value=(if(updated.activityType=="strength")StrengthStatistics.summary(current,all) else "${activityName(updated)} · ${localWorkoutDate(updated)}\nDuration: ${durationText(localDuration(updated))}${updated.effort?.let{"\nEffort: $it"}.orEmpty()}${updated.notes.takeIf{it.isNotBlank()}?.let{"\nNotes: $it"}.orEmpty()}")
        }
    }
    fun repeat(id: Long, done: () -> Unit) = change("Exercise list repeated. No sets copied.", done) { repository.repeat(id) }
    fun deleteWorkout(id: Long, done: () -> Unit) = change("Session deleted.", done) { repository.deleteWorkout(id); retainDeletedRunDecisions(database) }
    fun repeatImported(id: String, done: () -> Unit) = change("Imported exercise list repeated. No sets copied.", done) { importer.repeatWorkout(id) }
    fun editImportedRecord(id: String, weight: String, reps: String, distance: String, unit: String?, seconds: String, comment: String, done: () -> Unit) =
        change("Record saved.", done) { importer.updateRecord(id, weight, reps, distance, unit, seconds, comment) }
    fun duplicateImportedRecord(id: String) = change("Record duplicated.") { importer.duplicateRecord(id) }
    fun deleteImportedRecord(id: String, done: () -> Unit = {}) = change(null, done) { deletedNotices.send(DeletedSetUndo(imported=importer.deleteRecord(id))) }
    fun deleteImportedWorkout(id: String, done: () -> Unit) = change("Imported workout deleted.", done) { importer.deleteImportedWorkout(id); retainDeletedRunDecisions(database) }
    fun saveImportedNotes(id: String, notes: String) = change("Notes saved.") { importer.saveNotes(id, notes) }

    fun startEmpty(onReady: (Long) -> Unit) = change(null) { onReady(WorkoutStartRepository(database).startEmpty()) }
    fun resolveActiveAndStart(id: Long, action: ActiveWorkoutAction, planId: String?, onReady: (Long) -> Unit) = change(null) {
        val next = WorkoutStartRepository(database).resolveAndStart(id, action, planId)
        restController.sync()
        if (planId != null) { planEdit.value = null; planImportText.value = ""; duplicatePlanId.value = null }
        onReady(next)
    }
    fun addExercisesAndOpen(workoutId: Long, ids: List<Long>, onReady: (Long?) -> Unit) = change(null) {
        repository.addExercises(workoutId, ids)
        val entry = ids.singleOrNull()?.let { id -> database.dao().workoutEntries(workoutId).firstOrNull { it.exerciseId == id }?.id }
        onReady(entry)
    }
    fun startOverview(onReady: (Long) -> Unit) = change(null) { onReady(repository.start()) }
    fun startActivity(type: String, label: String, title: String, notes: String, effort: String?, onReady: (Long) -> Unit) =
        change(null) { onReady(repository.startActivity(type, label, title, notes, effort)) }
    fun logPastActivity(type: String, label: String, date: String, start: Long?, seconds: Double, title: String, notes: String,
        effort: String?, distance: Double?, unit: String?, onReady: (Long) -> Unit) =
        change(null) { onReady(repository.logPast(type, label, date, start, seconds, title, notes, effort, distance, unit)) }
    fun saveActivityDetails(id: Long, title: String, notes: String, effort: String?, distance: Double?, unit: String?, done: () -> Unit) =
        change(null, done) { repository.saveActivityDetails(id, title, notes, effort, distance, unit) }

    fun beginPastWorkout(input: WorkoutTimeInput, source: String, done: (Long) -> Unit) = change(null, failure = { workoutTimeError.value = it }) {
        workoutTimeError.value = null; done(workoutLifecycle.beginPast(input, source))
    }
    fun savePastWorkout(id: Long, done: () -> Unit) = change("Past workout saved.", done, failure = { workoutTimeError.value = it }) {
        workoutTimeError.value = null; workoutLifecycle.savePast(id)
    }
    fun editWorkoutTime(id: Long, input: WorkoutTimeInput, done: () -> Unit) = change("Workout timing saved.", done, failure = { workoutTimeError.value = it }) {
        workoutTimeError.value = null; workoutLifecycle.editTime(id, input); restController.sync()
    }
    fun resumeFinishedWorkout(id: Long, done: () -> Unit = {}) = change("Workout resumed; the unlogged gap stays excluded.", done, failure = { workoutTimeError.value = it }) {
        workoutTimeError.value = null; workoutLifecycle.resume(id)
    }
    fun allowLongWorkout(id: Long) = change("Stale checks paused for six hours.") { workoutLifecycle.allowLongWorkout(id) }
    fun acknowledgeAutoFinish(ids: List<Long>) = change(null) { workoutLifecycle.acknowledge(ids) }

    val stravaExportText = MutableStateFlow("")
    val stravaExportHeaders = MutableStateFlow<List<String>>(emptyList())
    val stravaExportPreview = MutableStateFlow<StravaExportPreview?>(null)
    val stravaExportKnown = MutableStateFlow<List<HealthSession>>(emptyList())
    val stravaExportWorking = MutableStateFlow(false)
    val stravaExportMessage = MutableStateFlow("Choose activities.csv from your own downloaded Strava account archive.")
    private var stravaExportJob: kotlinx.coroutines.Job? = null
    private var stravaExportGeneration = 0L
    private fun stravaFileWork(block: suspend () -> Unit) {
        if (stravaExportWorking.value) return
        val generation = ++stravaExportGeneration
        stravaExportWorking.value = true
        stravaExportJob = viewModelScope.launch(Dispatchers.IO) {
            try { block() }
            catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (generation == stravaExportGeneration) stravaExportMessage.value = error.message ?: "File import did not complete. Committed batches are retained; review and retry safely."
            } finally { if (generation == stravaExportGeneration) stravaExportWorking.value = false }
        }
    }
    fun readStravaFile(uri: Uri) = stravaFileWork { loadStravaText(readUtf8(uri, StravaOwnerExport.MAX_BYTES)) }
    fun inspectStravaText(text: String) = stravaFileWork { loadStravaText(text) }
    private suspend fun loadStravaText(text: String) {
        val headers = StravaOwnerExport.headers(text)
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        stravaExportText.value = text; stravaExportHeaders.value = headers; stravaExportPreview.value = null
        stravaExportMessage.value = "Confirm owner key, timestamp timezone and column units, then load a preview."
    }
    fun previewStravaFile(options: StravaExportOptions) = stravaFileWork {
        val preview = StravaOwnerExport.preview(stravaExportText.value, options)
        val known = healthImporter.known()
        val index = SourceMatchIndex(database.dao().workouts(), known)
        val matches = preview.candidates.associate { it.session.key to index.matches(it.session) }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        stravaExportKnown.value = known; stravaExportPreview.value = preview.copy(matches = matches)
        stravaExportMessage.value = "${preview.rows} file rows · ${preview.candidates.size} valid activities in range · ${preview.issues.size} row errors. Review possible matches before importing."
    }
    fun importStravaFile(choices: List<StravaImportChoice>) = stravaFileWork {
        val count = StravaExportImporter(database, healthReadMutex).apply(choices) { stravaExportMessage.value = "$it selected records processed. Workout logging remains available." }
        stravaExportKnown.value = healthImporter.known()
        stravaExportMessage.value = "$count selected activities processed. Existing workouts and saved sets were kept."
    }
    fun ignoreStravaFile(candidate: HealthCandidate) = stravaFileWork {
        healthImporter.ignore(candidate); stravaExportKnown.value = healthImporter.known()
        stravaExportMessage.value = "Activity ignored. The decision is included in training backups."
    }
    fun cancelStravaFile() {
        stravaExportJob?.cancel(); stravaExportGeneration++
        stravaExportWorking.value = false
        stravaExportMessage.value = "Stopped. Committed batches remain saved; the same owner key and activity IDs make a later retry safe."
    }

    fun cancelHealthRead() {
        if (healthReadJob?.isActive == true) {
            healthReadJob?.cancel()
            healthMessage.value = "Read stopped after leaving the foreground. Return and load the preview again; saved sessions were retained."
        }
    }
    fun healthForeground() {
        healthForeground = true
        if (staleWorkoutJob?.isActive != true) staleWorkoutJob = viewModelScope.launch(Dispatchers.IO) {
            localData.first { !it.loading }
            while (healthForeground) {
                try { workoutLifecycle.reconcile() }
                catch (error: Exception) { if (error is kotlinx.coroutines.CancellationException) throw error; notices.send("Workout time check failed. Saved sets are retained; review time manually.") }
                kotlinx.coroutines.delay(60_000)
            }
        }
        syncHealthOnOpen()
    }
    fun healthBackground() {
        healthForeground = false
        staleWorkoutJob?.cancel()
        cancelRunningImport()
        automaticHealthJob?.cancel()
        cancelHealthRead()
    }
    fun setAutomaticHealth(enabled: Boolean) = configureHealth(healthConnectionState.value.settings.copy(enabled = enabled))
    fun setHealthBackground(enabled: Boolean) = configureHealth(healthConnectionState.value.settings.copy(background = enabled))
    fun setHealthOrigins(origins: Set<String>) = configureHealth(healthConnectionState.value.settings.copy(origins = origins))
    fun setHealthActivities(activities: Set<String>) = configureHealth(healthConnectionState.value.settings.copy(activities = activities))
    private fun configureHealth(settings: HealthSyncSettings) {
        automaticHealthJob?.cancel()
        healthConnection.first.configure(settings)
        if (!settings.enabled || !settings.background) HealthSyncSchedule.cancel(getApplication())
        if (settings.enabled) syncHealthOnOpen(force = true)
    }
    fun syncHealthNow() { syncHealthOnOpen(force = true, manual = true) }
    private fun syncHealthOnOpen(force: Boolean = false, manual: Boolean = false) {
        if ((!manual && (!healthForeground || !healthConnectionState.value.settings.enabled)) ||
            android.os.Build.VERSION.SDK_INT < 28 || automaticHealthJob?.isActive == true) return
        val elapsed = android.os.SystemClock.elapsedRealtime()
        if (!force && elapsed - lastAutomaticRead < 60_000) return
        automaticHealthJob = viewModelScope.launch(Dispatchers.IO) {
            localData.first { !it.loading }
            if (androidx.health.connect.client.HealthConnectClient.getSdkStatus(getApplication()) != androidx.health.connect.client.HealthConnectClient.SDK_AVAILABLE) {
                healthConnection.first.update { it.copy(message = "Health Connect setup is needed. Install/update it, then grant read access.") }
                HealthSyncSchedule.cancel(getApplication()); return@launch
            }
            try {
                val source = HealthConnectSyncSource(getApplication())
                val access = source.access()
                HealthSyncSchedule.reconcile(getApplication(), healthConnectionState.value.settings, access)
                HealthSyncCoordinator(database, healthConnection.first, source, healthReadMutex)
                    .sync(if (manual) HealthSyncReason.MANUAL else HealthSyncReason.FOREGROUND)
                knownHealth.value = healthImporter.known()
                lastAutomaticRead = android.os.SystemClock.elapsedRealtime()
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                healthConnection.first.update { it.copy(working = false, errors = it.errors + 1, message = "Health Connect could not complete the sync. Review access and retry; saved activities are retained.") }
            }
        }
    }
    fun inspectHealth(days: Int) {
        require(days in 1..3650)
        if (android.os.Build.VERSION.SDK_INT < 28) return
        val end = java.time.Instant.now()
        readHealthWindow(end.minusSeconds(days * 86400L), end)
    }
    fun inspectHealthRange(first: String, last: String) {
        if (android.os.Build.VERSION.SDK_INT < 28) return
        try {
            val startDay = java.time.LocalDate.parse(first); val endDay = java.time.LocalDate.parse(last)
            require(startDay <= endDay && endDay <= java.time.LocalDate.now() && java.time.temporal.ChronoUnit.DAYS.between(startDay, endDay) <= 3650) { "Choose a valid range of up to ten years ending today or earlier." }
            val zone = java.time.ZoneId.systemDefault()
            readHealthWindow(startDay.atStartOfDay(zone).toInstant(), endDay.plusDays(1).atStartOfDay(zone).toInstant())
        } catch (error: Exception) { healthMessage.value = error.message ?: "Choose dates as YYYY-MM-DD." }
    }
    private fun readHealthWindow(start: java.time.Instant, end: java.time.Instant) {
        if (android.os.Build.VERSION.SDK_INT < 28) return
        if (healthReadJob?.isActive == true) return
        healthReading.value = true
        healthReadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                healthReadMutex.withLock {
                    val context = getApplication<Application>()
                    require(androidx.health.connect.client.HealthConnectClient.getSdkStatus(context) == androidx.health.connect.client.HealthConnectClient.SDK_AVAILABLE) { "Install or update Health Connect, then retry." }
                    val reader = HealthConnectReader(context); val access = reader.access()
                    require(access.exercise) { access.message }
                    healthMessage.value = "Reading the requested interval; workout logging remains available…"
                    val candidates = reader.sessions(start, end)
                    val enriched = candidates.map { reader.enrich(it) }
                    knownHealth.value = healthImporter.known()
                    healthCandidates.value = enriched
                    healthConnection.first.update { it.copy(availableOrigins = it.availableOrigins + enriched.associate { c -> c.session.originPackage to c.session.sourceName }) }
                    val coverage = if (access.history) "Extended history read permission is granted. Records still depend on what Garmin published."
                        else "Health Connect may restrict reads to 30 days before the first permission grant. Older coverage is not confirmed."
                    healthMessage.value = "Requested ${start} to ${end}. ${enriched.size} returned activities.\n$coverage\n${access.message}"
                }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                healthMessage.value = if (error is SecurityException) "Read access changed. Review Health Connect permissions; saved activities are retained."
                    else error.message ?: "The read is incomplete. Retry safely; saved activities are retained."
            } finally { healthReading.value = false }
        }
    }
    fun ignoreHealth(candidate: HealthCandidate) = change(null) {
        healthImporter.ignore(candidate)
        healthConnection.first.update { it.copy(reviewKeys = it.reviewKeys - candidate.session.key) }
        knownHealth.value = healthImporter.known()
        healthCandidates.value = healthCandidates.value.filterNot { it.session.key == candidate.session.key }
    }
    fun importHealth(candidate: HealthCandidate, attachTo: Long? = null, attachImported: String? = null, done: () -> Unit) = change(null, done) {
        val id = healthImporter.import(candidate, attachTo, attachImported)
        healthConnection.first.update { it.copy(reviewKeys = it.reviewKeys - candidate.session.key) }
        knownHealth.value = healthImporter.known()
        notices.send(if (id == null) "Already imported; the deleted local session was not recreated." else "Activity saved. Local notes, sets and timing preserved.")
    }
    fun logStrength(entryId: Long, weight: String, reps: String, setId: Long?, comment: String, done: () -> Unit,
        distance: String? = null, unit: String? = null, seconds: String? = null, loadMode: String? = null, isWarmUp: Boolean? = null, actualRir:String?=null,actualRpe:String?=null) =
        change(null, done) { repository.saveSet(entryId, weight, reps, setId, comment, distance, unit, seconds, loadMode=loadMode, isWarmUp=isWarmUp,actualRir=actualRir,actualRpe=actualRpe) }
    fun logCardio(entryId: Long, distance: String, unit: String, seconds: String, comment: String, setId: Long?, done: () -> Unit) =
        change(null, done) { repository.saveCardio(entryId, distance, unit, seconds, comment, setId) }
    fun logImported(workoutId: String, exercise: String, category: String, recordId: String?, weight: String, reps: String,
        distance: String, unit: String?, seconds: String, comment: String, done: () -> Unit) = change(null, done) {
        if (recordId == null) importer.addRecord(workoutId, exercise, category, weight, reps, distance, unit, seconds, comment)
        else importer.updateRecord(recordId, weight, reps, distance, unit, seconds, comment)
    }
    fun saveMeasurement(id: String?, name: String, value: String, unit: String, unitName: String, date: String, time: String, comment: String, done: () -> Unit) =
        change(null, done) { importer.saveMeasurement(id, name, value, unit, unitName, date, time, comment) }
    private val deletedMeasurementsChannel = Channel<BodyMeasurement>(Channel.BUFFERED)
    val deletedMeasurements = deletedMeasurementsChannel.receiveAsFlow()
    fun deleteMeasurement(id: String, done: () -> Unit) = change(null, done) {
        val record = requireNotNull(database.importedDao().measurement(id)) { "Measurement no longer exists." }
        importer.deleteMeasurement(id); deletedMeasurementsChannel.send(record)
    }
    fun undoDeletedMeasurement(record: BodyMeasurement) = change(null) {
        database.withTransaction {
            require(database.importedDao().imported(record.importId) != null) { "The measurement source was removed." }
            require(database.importedDao().measurement(record.id) == null) { "This measurement is already present." }
            database.importedDao().insertMeasurement(record)
        }
    }
    fun saveBodyProfile(profile: BodyProfile, done: () -> Unit) = change(null, done) {
        validateBodyProfile(profile)
        database.bodyProfileDao().put(profile)
    }
    fun bodyChartRange(range: String, defaultUnit: String) = change(null) {
        database.withTransaction {
            val profile = database.bodyProfileDao().get() ?: BodyProfile(weightUnit = defaultUnit)
            database.bodyProfileDao().put(profile.copy(chartRange = range).also { validateBodyProfile(it) })
        }
    }

    fun recoveryBackups():List<java.io.File> = java.io.File(getApplication<Application>().filesDir,"repair-backups").listFiles().orEmpty().filter{it.extension=="json"}.sortedByDescending{it.lastModified()}
    fun exportRecovery(uri:Uri,name:String)=change("Recovery backup exported.") {
        val file=recoveryBackups().firstOrNull{it.name==name} ?: error("Recovery backup no longer exists.")
        withContext(Dispatchers.IO) {
            requireNotNull(getApplication<Application>().contentResolver.openOutputStream(uri,"wt")).use{out->file.inputStream().use{it.copyTo(out)}}
        }
    }
    fun export(uri: Uri) = change("Backup exported. Progress photos are not included.") {
        withContext(Dispatchers.IO) {
            captureFavouritePreferences()
            val json = BackupCodec.encode(repository.backup())
            val resolver = getApplication<Application>().contentResolver
            requireNotNull(resolver.openOutputStream(uri, "wt")) { "Unable to open the selected file." }
                .bufferedWriter(Charsets.UTF_8).use { it.write(json) }
        }
    }
    fun preparePhotos(uris: List<Uri>) = change(null) {
        photoRecovery.join()
        val drafts = mutableListOf<PhotoDraft>()
        try {
            for (uri in uris.take(20)) drafts.add(photoRepository.prepare(uri))
            photoDrafts.value = drafts
        } catch (error: Throwable) { photoRepository.discard(drafts); throw error }
    }
    fun savePhotoDraft(date: String, angle: String, note: String) {
        val draft = photoDrafts.value.firstOrNull() ?: return
        change("Photo saved.") {
            photoRepository.save(draft, date, angle, note)
            photoDrafts.value = photoDrafts.value.drop(1)
        }
    }
    fun cancelPhotos() = change(null) {
        photoRepository.discard(photoDrafts.value)
        photoDrafts.value = emptyList()
    }
    fun editPhoto(id: String, date: String, angle: String, note: String, done: () -> Unit) =
        change("Photo details saved.", done) { photoRepository.edit(id, date, angle, note) }
    fun deletePhoto(id: String, done: () -> Unit) = change("App copy deleted.", done) { photoRepository.delete(id) }
    fun exportPhotos(uri: Uri) = change("Backup exported with progress photos.") {
        captureFavouritePreferences(); photoRecovery.join(); photoBackup.export(uri)
    }

    fun exportAnalysis(uri: Uri) = change("Analysis JSON exported.") {
        withContext(Dispatchers.IO) {
            val json = BackupCodec.analysis(repository.backup())
            requireNotNull(getApplication<Application>().contentResolver.openOutputStream(uri, "wt")) { "Unable to open selected file." }
                .bufferedWriter(Charsets.UTF_8).use { it.write(json) }
        }
    }

    fun inspectOriginal(uri: Uri, native: Boolean) = change("History parsed. Review units and counts before importing.") {
        val document = withContext(Dispatchers.IO) {
            val resolver = getApplication<Application>().contentResolver
            val name = resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: "Selected export"
            if (native) {
                val file = java.io.File.createTempFile("original-history-", ".fitnotes", getApplication<Application>().cacheDir)
                try {
                    requireNotNull(resolver.openInputStream(uri)) { "Cannot read selected backup." }.use { input ->
                        file.outputStream().use { output ->
                            val buffer = ByteArray(8192)
                            var bytes = 0
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                bytes += count
                                require(bytes <= HistoryImportReader.MAX_BYTES) { "Original backup exceeds 20 MB." }
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    HistoryImportReader.nativeBackup(file, name)
                } finally {
                    file.delete()
                    java.io.File(file.path + "-wal").delete()
                    java.io.File(file.path + "-shm").delete()
                }
            } else HistoryImportReader.workoutCsv(readUtf8(uri, HistoryImportReader.MAX_BYTES), name)
        }
        previouslyImported.value = importer.alreadyImported(document.id)
        pendingImport.value = document
    }

    fun confirmImport(plan: ImportPlan, done: () -> Unit) {
        if (plan.document.id != pendingImport.value?.id) return
        change(null, {
            pendingImport.value = null; previouslyImported.value = null; done()
        }) { notices.send(importer.importHistory(plan).message) }
    }
    fun cancelImport() { if (!busy.value) { pendingImport.value = null; previouslyImported.value = null } }

    fun offerRecoveredBackup() {
        if (!offeredSystemBackup && !busy.value) {
            offeredSystemBackup = true
            if (systemBackup.hasRecovery()) reviewSystemBackup()
        }
    }

    fun reviewSystemBackup() = change("Recovered backup validated. Review before restoring.") {
        restoringSystemBackup = false
        pendingRestore.value = null
        photoRecovery.join()
        photoBackup.discard(pendingPhotoRestore.value)
        pendingPhotoRestore.value = null
        pendingRestore.value = withContext(Dispatchers.IO) { SystemBackupSnapshot.read(systemBackup.file) }
        restoringSystemBackup = true
    }

    fun inspectBackup(uri: Uri) = change("Backup validated. Review before restoring.") {
        restoringSystemBackup = false
        photoRecovery.join()
        pendingRestore.value = null
        photoBackup.discard(pendingPhotoRestore.value)
        pendingPhotoRestore.value = null
        val isArchive = withContext(Dispatchers.IO) {
            getApplication<Application>().contentResolver.openInputStream(uri)?.use { it.read() == 80 && it.read() == 75 } ?: false
        }
        if (isArchive) {
            val preview = photoBackup.inspect(uri)
            pendingPhotoRestore.value = preview
            pendingRestore.value = preview.backup
        } else pendingRestore.value = withContext(Dispatchers.IO) { BackupCodec.decode(readUtf8(uri, BackupCodec.MAX_BYTES)) }
    }

    fun confirmRestore(done: () -> Unit) {
        val backup = pendingRestore.value ?: return
        change("Backup restored.", {
            pendingRestore.value = null
            pendingPhotoRestore.value = null
            cancelProgramImportState()
            loadAdviceOpen.value=false;loadAdviceRows.value=emptyList()
            done()
        }) {
            automaticHealthJob?.cancel()
            cancelStravaFile(); stravaExportPreview.value = null
            healthConnection.first.resetAfterRestore()
            HealthSyncSchedule.cancel(getApplication())
            val photos = pendingPhotoRestore.value
            if (photos == null) repository.restore(backup) else photoBackup.restore(photos)
            backup.trainingPreferences?.let { preferences->val values=org.json.JSONArray(preferences.favouriteKeys);val keys=(0 until values.length()).map{values.getString(it)}.toSet();getApplication<Application>().getSharedPreferences("appearance",android.content.Context.MODE_PRIVATE).edit().putStringSet("favourite_exercises",keys).apply() }
            restController.sync()
            if (restoringSystemBackup) {
                withContext(Dispatchers.IO) {
                    runCatching { systemBackup.discardRecovery() }.onFailure {
                        systemBackup.failed("Training was restored, but the recovered backup file could not be removed.")
                    }
                }
                restoringSystemBackup = false
            }
        }
    }

    fun cancelRestore() = change(null) {
        restoringSystemBackup = false
        photoBackup.discard(pendingPhotoRestore.value)
        pendingRestore.value = null; pendingPhotoRestore.value = null
    }

    private fun readUtf8(uri: Uri, maxBytes: Int): String {
        val bytes = ByteArrayOutputStream()
        requireNotNull(getApplication<Application>().contentResolver.openInputStream(uri)) { "Unable to read selected file." }.use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(bytes.size() + count <= maxBytes) { "Selected file exceeds the supported size limit." }
                bytes.write(buffer, 0, count)
            }
        }
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return decoder.decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
    }

    val historyMergeReview = MutableStateFlow<HistoryMergePreview?>(null)
    val historyMergeError = MutableStateFlow<String?>(null)
    private suspend fun repairBackup(): java.io.File = withContext(Dispatchers.IO) {
        val folder=java.io.File(getApplication<Application>().filesDir,"repair-backups").apply{mkdirs()}
        val file=java.io.File(folder,"before-repair-${System.currentTimeMillis()}.json")
        file.writeText(BackupCodec.encode(repository.backup()))
        require(file.length()>0){"Unable to save a repair backup."}
        file
    }
    fun mergeHistory() = change("Workouts merged. A recovery backup is saved on this device.",failure={historyMergeError.value=it}) {
        val preview=historyMergeReview.value ?: return@change
        repairBackup();importer.merge(preview);historyMergeReview.value=null
    }
    override fun onCleared() {
        super.onCleared()
        staleWorkoutJob?.cancel()
        cancelRunningImport()
        database.close()
    }
}
