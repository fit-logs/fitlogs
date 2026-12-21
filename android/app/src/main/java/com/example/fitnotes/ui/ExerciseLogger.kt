package com.example.fitnotes.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import kotlinx.coroutines.launch
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.example.fitnotes.AppData
import com.example.fitnotes.FitNotesViewModel
import com.example.fitnotes.data.*

@Composable
fun ExerciseLogger(session:NotebookSession,exercise:NotebookExercise,all:List<NotebookSession>,data:AppData,model:FitNotesViewModel,busy:Boolean,editable:Boolean,
    onBack:()->Unit,onSwitch:(String)->Unit,onAdd:()->Unit,onEditWorkout:()->Unit,onHistory:(String)->Unit,onSavePast:()->Unit={}) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var switcher by remember { mutableStateOf(false) }
    var swapping by rememberSaveable { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var selectedSet by remember { mutableStateOf<NotebookSet?>(null) }
    var deletingSet by remember { mutableStateOf<NotebookSet?>(null) }
    var extra by remember { mutableStateOf(false) }
    var extraWeight by rememberSaveable { mutableStateOf<String?>(null) }
    var extraReps by rememberSaveable { mutableStateOf<String?>(null) }
    var showNote by rememberSaveable { mutableStateOf(false) }
    var manualRest by remember { mutableStateOf(false) }
    val previous=remember(all,session,exercise){previousExerciseSessions(all,session,exercise)}
    val runs by model.planRuns.collectAsState()
    val run=runs.firstOrNull{it.run.workoutId==session.local?.workout?.id}
    val targets=run?.exercises?.firstOrNull{it.entry.id==exercise.entryId}
    val entryNote=targets?.entry?.planNote ?: session.local?.entries?.firstOrNull{it.entry.id==exercise.entryId}?.entry?.planNote.orEmpty()
    val allPreviews by model.loggerPreviews.collectAsState()
    val previews = allPreviews.values.filter { it.sessionKey == session.key && it.exerciseKey == exercise.key }
    val rows = loggerRows(exercise.sets, previews)
    val savingKeys = previews.filter { it.isVisible(exercise.sets) }.map { it.displayKey }.toSet()
    val addingSet = previews.any { it.previousKey == null && it.row.local?.targetId == null }
    val pending=targets?.let{pendingTargets(it,rows.mapNotNull{set->set.local})}.orEmpty()
    var currentId by rememberSaveable { mutableStateOf(pending.firstOrNull()?.id) }
    var focusId by remember { mutableStateOf<Long?>(null) }

    val listState=rememberLazyListState()
    val scope=rememberCoroutineScope()
    val loadModes=(targets?.ordered?.map{it.loadMode}.orEmpty()+exercise.sets.mapNotNull{it.local?.loadMode}).distinct()
    val loadLabel=when(loadModes.singleOrNull()){LoadMode.BODYWEIGHT->"Added kg";LoadMode.ASSISTANCE->"Assist kg";LoadMode.REPS_ONLY->"Load";else->"kg"}
    BackHandler(enabled=swapping) { swapping=false }
    if (swapping && exercise.entryId != null) {
        ExercisePicker(data.exercises, setOfNotNull(exercise.canonicalId), emptyList(), emptyMap(), busy,
            onCancel = { swapping = false },
            onSelect = { ids -> ids.singleOrNull()?.let { id -> model.swapExercise(exercise.entryId,id) { replacement -> swapping=false;onSwitch("entry:$replacement") } } },
            onCreate = {}, singleSelection = true, aliases = data.exerciseAliases, allowCreation = false,
            title = "Swap exercise", actionLabel = "Swap",
            description = if(exercise.sets.isNotEmpty()) "Logged sets stay under ${exercise.name}. Choose new weights for the replacement." else "Keep the sets and reps. Choose new weights.")
        return
    }
    Column(Modifier.fillMaxSize()) {
        NotebookBar(exercise.name,onBack,"Back to workout") {
            if(editable && exercise.entryId!=null)IconButton(onClick={showNote=!showNote}){Icon(Icons.Filled.Edit,"Exercise note")}
            IconButton(onClick={switcher=true}){Icon(Icons.AutoMirrored.Filled.List,"Switch exercise")}
            OverflowMenu { close ->
                if(!editable)MenuAction("Edit workout"){close();onEditWorkout()}
                if(session.local!=null&&!session.completed)MenuAction("Rest timer"){close();manualRest=true}
                if(editable && exercise.entryId!=null)MenuAction("Exercise settings"){close();showNote=true}
                if(editable && exercise.entryId!=null)MenuAction("Swap exercise"){close();swapping=true}
                if(editable && exercise.entryId!=null)MenuAction("Remove exercise"){close();remove=true}
            }
        }
        if(session.local?.workout?.historicalDraft == true || exercise.entryId != null) {
            // Text actions wrap independently without squeezing the exercise title.
            FlowRow(Modifier.fillMaxWidth().padding(horizontal=12.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                if(session.local?.workout?.historicalDraft == true) TextButton(onClick=onSavePast,enabled=!busy){Text("Save past workout")}
                if(exercise.entryId != null) TextButton(onClick={model.reviewEntryWeights(exercise.entryId)},enabled=!busy){Text("Suggested weights")}
            }
        }
        if(entryNote.isNotBlank() || showNote) {
            if(entryNote.isNotBlank())TextButton(onClick={showNote=!showNote},contentPadding=PaddingValues(horizontal=16.dp),modifier=Modifier.heightIn(min=48.dp)) { Text(if(entryNote.length<90)entryNote else "Exercise note",style=MaterialTheme.typography.bodySmall) }
            if(showNote) {
                if(editable && exercise.entryId!=null) { var draft by rememberSaveable(exercise.key,entryNote){mutableStateOf(entryNote)}
                    Column(Modifier.padding(horizontal=16.dp)) { OutlinedTextField(draft,{draft=it.take(2000)},label={Text("Exercise note")},modifier=Modifier.fillMaxWidth(),maxLines=4);TextButton(onClick={model.saveExerciseNote(exercise.entryId,draft){showNote=false}},enabled=!busy){Text("Save note")} }
                } else Text(entryNote,Modifier.padding(horizontal=16.dp,vertical=4.dp))
            }
        }
        PrimaryTabRow(selectedTabIndex=tab) { Tab(tab==0,{tab=0},text={Text("Log")});Tab(tab==1,{tab=1},text={Text("History")}) }
        previous.firstOrNull()?.let { Text("Last: "+compactResults(it.second.sets),Modifier.padding(horizontal=16.dp,vertical=10.dp),style=MaterialTheme.typography.bodyMedium) }
        if(tab==1)LazyColumn(Modifier.weight(1f).testTag("logger-history-list"),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            if(previous.isNotEmpty()) item {
                // Use the same actual-result conversion as Progress. These rows
                // have already been matched by canonical identity/explicit alias.
                val records=remember(previous) {
                    observations(previous.map{(workout,matched)->workout.copy(exercises=listOf(matched))})
                        .map{observation->observation.copy(results=observation.results.map{it.copy(exerciseKey="logger-history")})}
                }
                if(records.any{it.completed&&it.activity=="strength"&&it.results.isNotEmpty()}) ExerciseHistoryGraph(records,onHistory)
            }
            else item { Text("No previous sessions.") }
            items(previous,key={it.first.key}) { (workout,e) ->
                Column { TextButton(onClick={onHistory(workout.key)},contentPadding=PaddingValues(0.dp),modifier=Modifier.heightIn(min=48.dp)){Text(prettyDay(workout.date)+workout.timeLabel.takeIf{it.isNotBlank()}?.let{" · $it"}.orEmpty())};val columns=setColumns(e.sets);NotebookSetHeader(columns);e.sets.forEachIndexed{index,set->NotebookSetRow(set,index+1,columns=columns);HorizontalDivider()} }
            }
        } else BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val tableWidth=maxWidth
            Box(Modifier.width(tableWidth)) {
                LazyColumn(Modifier.fillMaxSize().testTag("logger-list"),state=listState,contentPadding=PaddingValues(16.dp)) {
                    if(targets!=null || rows.isNotEmpty()) item { Row(Modifier.fillMaxWidth().padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text("Set",Modifier.width(48.dp),style=MaterialTheme.typography.labelMedium)
                        Text(loadLabel,Modifier.weight(1f),style=MaterialTheme.typography.labelMedium)
                        Text("Reps",Modifier.weight(1f),style=MaterialTheme.typography.labelMedium);Spacer(Modifier.width(48.dp))
                    } }
                    targets?.let{planned->items(planned.ordered,key={"target:${it.id}"}) { target ->
                        val index=planned.ordered.indexOf(target)
                        val result=rows.firstOrNull{it.local?.targetId==target.id}
                        if(result!=null) LoggerResultRow(result,index+1,editable,!busy,result.key in savingKeys,
                            onEdit={selectedSet=result},onDelete={deletingSet=result},
                            onUncheck=if(editable && !session.completed && !result.cardio && result.local!=null) ({ model.deleteSet(result.local.id) }) else null)
                        else PendingSetRow(target,index+1,currentId==target.id,focusId==target.id,busy,!editable,
                            onSelect={currentId=target.id},onSkip={model.skipTarget(target.id,!target.skipped)},onApply={value->model.applyRemainingWeight(exercise.entryId!!,value)},onComplete={weight,reps->
                                model.completeLoggerTarget(session.key,exercise.key,target,weight,reps) {
                                    scope.launch {
                                        val next=pending.firstOrNull{it.id!=target.id};currentId=next?.id;focusId=next?.id
                                        val global=run?.let{plannedSequence(it)}?.firstOrNull{t->t.id!=target.id && !t.skipped && session.local!!.entries.flatMap{it.sets}.none{it.targetId==t.id}}
                                        if(global!=null && global.entryId!=exercise.entryId && (next==null || planned.entry.supersetGroup.isNotBlank()))session.exercises.firstOrNull{it.entryId==global.entryId}?.let{onSwitch(it.key)}
                                        else if(next!=null)listState.animateScrollToItem(planned.ordered.indexOf(next)+1)
                                    }
                                }
                            });HorizontalDivider()
                    } }
                    val recorded=if(targets==null) rows else rows.filter{it.local?.targetId==null}
                    items(recorded,key={it.key}) { set ->
                        LoggerResultRow(set,(targets?.ordered?.size ?: 0)+recorded.indexOf(set)+1,editable,!busy,set.key in savingKeys,
                            onEdit={selectedSet=set},onDelete={deletingSet=set},
                            onUncheck=if(editable && !session.completed && !set.cardio && set.local!=null) ({ model.deleteSet(set.local.id) }) else null)
                        HorizontalDivider()
                    }
                    if(editable)item(key="set-entry") {
                        if(targets==null && exercise.entryId!=null && session.activity=="strength" && exercise.sets.none{it.cardio}) {
                            QuickSetEntry(exercise,session,model,busy,addingSet,
                                setEntrySuggestion(exercise.copy(sets=rows),emptyList(),previous.firstOrNull()?.second),
                                options={weight,reps->extraWeight=weight;extraReps=reps;extra=true})
                        } else TextButton(onClick={extra=true},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp),enabled=!busy&&!addingSet){Text("Add set")}
                    }
                }
            }
        }

    }
    val suggestion=setEntrySuggestion(exercise,targets?.ordered.orEmpty(),previous.firstOrNull()?.second)
    if(selectedSet!=null || extra)SetEditDialog(selectedSet,exercise,session,model,busy,targets!=null,suggestion.mode,
        extraWeight ?: suggestion.weight,extraReps ?: suggestion.reps,
        onDelete={set->selectedSet=null;deletingSet=set},
        onClose={selectedSet=null;extra=false;extraWeight=null;extraReps=null})
    deletingSet?.let { set ->
        NotebookConfirm("Delete set?","You can undo this after deleting.","Delete",busy,{deletingSet=null}) {
            if (set.local != null) model.deleteSet(set.local.id) { deletingSet=null }
            else set.imported?.let { model.deleteImportedRecord(it.id) { deletingSet=null } }
        }
    }
    if(manualRest && session.local!=null) {
        var seconds by rememberSaveable{mutableStateOf("90")}
        AlertDialog(onDismissRequest={manualRest=false},title={Text("Rest timer")},text={OutlinedTextField(seconds,{seconds=it},label={Text("Seconds")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))},confirmButton={TextButton(onClick={model.startRest(session.local.workout.id,seconds.toInt());manualRest=false},enabled=seconds.toIntOrNull() in 1..7200){Text("Start")}},dismissButton={TextButton(onClick={manualRest=false}){Text("Cancel")}})
    }
    if(switcher)AlertDialog(onDismissRequest={switcher=false},title={Text("Exercises")},text={LazyColumn(Modifier.heightIn(max=400.dp)){items(session.exercises,key={it.key}){e->TextButton(onClick={switcher=false;onSwitch(e.key)},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)){Text(e.name)}}}},confirmButton={if(editable)TextButton(onClick={switcher=false;onAdd()}){Text("Add exercise")}},dismissButton={TextButton(onClick={switcher=false}){Text("Close")}})
    if(remove && exercise.entryId!=null)NotebookConfirm("Remove exercise?","This also deletes its saved sets.","Remove",busy,{remove=false}){model.removeExercise(exercise.entryId){remove=false;onBack()}}
}

/** Draft values stay in the logger's existing per-exercise SaveableStateProvider. */
@Composable
private fun QuickSetEntry(exercise:NotebookExercise,session:NotebookSession,model:FitNotesViewModel,busy:Boolean,saving:Boolean,suggestion:SetEntrySuggestion,options:(String,String)->Unit) {
    var weightDraft by rememberSaveable(session.key,exercise.key){mutableStateOf<String?>(null)}
    val weight=weightDraft ?: suggestion.weight
    var repsDraft by rememberSaveable(session.key,exercise.key){mutableStateOf<String?>(null)}
    val reps=repsDraft ?: suggestion.reps
    val mode=suggestion.mode
    val focus=LocalFocusManager.current
    val keyboard=LocalSoftwareKeyboardController.current
    val actualWeight=if(mode==LoadMode.REPS_ONLY)"" else weight
    val valid=runCatching { InputRules.parseSet(if(actualWeight.isBlank())"0" else actualWeight,reps) }.isSuccess
    fun complete() {
        if (!busy && !saving && valid &&
            model.saveLoggerSet(session,exercise,null,actualWeight,reps,mode,"","km","","",cardio=false)) {
            weightDraft=null;repsDraft=null;focus.clearFocus();keyboard?.hide()
        }
    }
    Column(Modifier.fillMaxWidth().padding(top=12.dp).testTag("quick-set-entry"),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            if(mode!=LoadMode.REPS_ONLY) OutlinedTextField(weight,{weightDraft=it},singleLine=true,enabled=!busy,
                label={Text(when(mode){LoadMode.BODYWEIGHT->"Added kg";LoadMode.ASSISTANCE->"Assistance kg";else->"kg"})},
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal,imeAction=ImeAction.Next),
                modifier=Modifier.weight(1f).testTag("quick-weight"))
            OutlinedTextField(reps,{repsDraft=it},singleLine=true,enabled=!busy,label={Text("Reps")},
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number,imeAction=ImeAction.Done),
                keyboardActions=KeyboardActions(onDone={complete()}),modifier=Modifier.weight(1f).testTag("quick-reps"))
            Checkbox(checked=false,onCheckedChange={if(it) complete()},enabled=!busy&&!saving&&valid,
                modifier=Modifier.size(48.dp).align(Alignment.CenterVertically).testTag("quick-complete").semantics { contentDescription="Complete set" })
        }
        TextButton(onClick={options(weight,reps)},enabled=!busy&&!saving,modifier=Modifier.heightIn(min=48.dp)){Text("Set options")}
    }
}

@Composable
private fun LoggerResultRow(set:NotebookSet,number:Int,editable:Boolean,enabled:Boolean,saving:Boolean,
    onEdit:()->Unit,onDelete:()->Unit,onUncheck:(()->Unit)?=null) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min=56.dp),verticalAlignment=Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min=56.dp).testTag("saved-set:${set.key}").then(if(editable && !saving)Modifier.clickable(enabled=enabled,onClick=onEdit) else Modifier),
            verticalAlignment=Alignment.CenterVertically) {
            Text(number.toString(),Modifier.width(48.dp),color=MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if(set.cardio)set.distance?.let{weightText(it)+" "+set.unit}.orEmpty() else if(set.local?.loadMode==LoadMode.REPS_ONLY)"—" else if(set.local?.loadMode==LoadMode.BODYWEIGHT && (set.weight==null||set.weight==0.0))"Bodyweight" else set.weight?.let(::weightText).orEmpty(),Modifier.weight(1f),style=MaterialTheme.typography.bodyLarge)
            Text(if(set.cardio)set.seconds?.let(::durationText).orEmpty() else set.reps?.toString().orEmpty(),Modifier.weight(1f),style=MaterialTheme.typography.bodyLarge)
        }
        if (saving) Box(Modifier.size(48.dp).semantics { contentDescription="Saving set $number" },contentAlignment=Alignment.Center) {
            CircularProgressIndicator(Modifier.size(16.dp),strokeWidth=2.dp)
        } else if (onUncheck != null) {
            Checkbox(checked=true,onCheckedChange={if(!it) onUncheck()},enabled=enabled,
                modifier=Modifier.size(48.dp).testTag("uncheck-set:${set.key}").semantics { contentDescription="Uncheck set $number" })
        } else if (editable) Box {
            IconButton(onClick={menu=true},enabled=enabled,modifier=Modifier.size(48.dp)) {
                Icon(Icons.Filled.MoreVert,"Set $number actions")
            }
            DropdownMenu(menu,{menu=false}) {
                MenuAction("Edit set"){menu=false;onEdit()}
                MenuAction("Delete set"){menu=false;onDelete()}
            }
        } else Text("✓",Modifier.width(48.dp),color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun PendingSetRow(target:WorkoutSetTarget,number:Int,selected:Boolean,focus:Boolean,busy:Boolean,readOnly:Boolean,onSelect:()->Unit,onSkip:()->Unit,onApply:(String)->Unit,onComplete:(String,String)->Unit) {
    var weight by rememberSaveable(target.id,target.weightValue,target.weightUnit){mutableStateOf(if(target.weightUnit=="bodyweight")"" else suggestedActualWeight(target.target))}
    var reps by rememberSaveable(target.id,target.repsMin){mutableStateOf(target.repsMin?.toString().orEmpty())}
    var menu by remember { mutableStateOf(false) }
    var weightEditor by remember { mutableStateOf(false) }
    val requester=remember{FocusRequester()}
    LaunchedEffect(focus) { if(focus && !target.skipped && !readOnly)requester.requestFocus() }
    val valid=runCatching{InputRules.parseSet(if(weight.isBlank())"0" else weight,reps)}.isSuccess
    Column(Modifier.fillMaxWidth().testTag("run-target:${target.id}").background(if(selected)MaterialTheme.colorScheme.primaryContainer.copy(alpha=.45f) else MaterialTheme.colorScheme.surface)) {
        Row(Modifier.heightIn(min=56.dp),verticalAlignment=Alignment.CenterVertically) {
            Box(Modifier.width(48.dp)) {
                TextButton(onClick={menu=true},contentPadding=PaddingValues(0.dp),modifier=Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp).semantics { contentDescription="Set $number options" }){Text(number.toString())}
                DropdownMenu(menu,{menu=false}) { MenuAction(if(target.skipped)"Unskip" else "Skip"){menu=false;onSkip()};MenuAction("Edit weight"){menu=false;weightEditor=true} }
            }
            if(target.skipped)Text("Skipped",Modifier.weight(2f),color=MaterialTheme.colorScheme.onSurfaceVariant)
            else {
                if(target.loadMode==LoadMode.REPS_ONLY)Text("—",Modifier.weight(1f)) else OutlinedTextField(weight,{weight=it},singleLine=true,enabled=!busy&&!readOnly,
                    placeholder={if(target.weightUnit=="bodyweight")Text("Bodyweight",style=MaterialTheme.typography.bodySmall)},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),
                    modifier=Modifier.weight(1f).padding(end=4.dp).onFocusChanged{if(it.isFocused)onSelect()}.testTag("weight:${target.id}").semantics { contentDescription="Set $number weight in kilograms" })
                OutlinedTextField(reps,{reps=it},singleLine=true,enabled=!busy&&!readOnly,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),
                    modifier=Modifier.weight(1f).padding(end=4.dp).focusRequester(requester).onFocusChanged{if(it.isFocused)onSelect()}.testTag("reps:${target.id}").semantics { contentDescription="Set $number reps" })
            }
            Checkbox(false,{if(valid)onComplete(weight,reps)},enabled=!target.skipped&&valid&&!busy&&!readOnly,modifier=Modifier.size(48.dp).testTag("complete-target:${target.id}").semantics { contentDescription="Complete set $number" })
        }
        if(selected && target.repsMin!=target.repsMax && target.repsMin!=null)Text("Target: ${target.repsMin}–${target.repsMax} reps",Modifier.padding(start=48.dp,bottom=8.dp),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if(weightEditor) {
        var draft by remember{mutableStateOf(weight)}
        AlertDialog(onDismissRequest={weightEditor=false},title={Text("Weight")},text={Column{OutlinedTextField(draft,{draft=it},label={Text("kg")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal));TextButton(onClick={onApply(if(draft.isBlank())"" else "$draft kg");weight=draft;weightEditor=false},enabled=!busy){Text("Apply weight to remaining sets")}}},confirmButton={TextButton(onClick={weight=draft;weightEditor=false}){Text("Done")}},dismissButton={TextButton(onClick={weightEditor=false}){Text("Cancel")}})
    }
}

@Composable
private fun SetEditDialog(set:NotebookSet?,exercise:NotebookExercise,session:NotebookSession,model:FitNotesViewModel,busy:Boolean,hasPlan:Boolean,defaultMode:String,initialWeight:String,initialReps:String,onDelete:(NotebookSet)->Unit,onClose:()->Unit) {
    var weight by rememberSaveable(set?.key){mutableStateOf(if(set==null)initialWeight else set.weight?.let(::weightText).orEmpty())}
    var reps by rememberSaveable(set?.key){mutableStateOf(if(set==null)initialReps else set.reps?.toString().orEmpty())}
    var mode by rememberSaveable(set?.key){mutableStateOf(set?.local?.loadMode ?: defaultMode)}
    var note by rememberSaveable(set?.key){mutableStateOf(set?.comment.orEmpty())}
    var cardio by rememberSaveable(set?.key){mutableStateOf(set?.cardio==true)}
    var distance by rememberSaveable(set?.key){mutableStateOf(set?.distance?.let(::weightText).orEmpty())}
    var seconds by rememberSaveable(set?.key){mutableStateOf(set?.seconds?.let(::weightText).orEmpty())}
    var unit by rememberSaveable(set?.key){mutableStateOf(set?.unit ?: "km")}
    var settings by remember { mutableStateOf(false) }
    var showSetNote by rememberSaveable(set?.key){mutableStateOf(set?.comment?.isNotBlank()==true)}
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest=onClose,title={Text(if(set==null)"Add set" else "Edit set")},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        if(!cardio) { OutlinedTextField(weight,{weight=it},label={Text(when(mode){LoadMode.BODYWEIGHT->"Added kg";LoadMode.ASSISTANCE->"Assistance kg";else->"kg"})},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),modifier=Modifier.fillMaxWidth().testTag("edit-weight"));OutlinedTextField(reps,{reps=it},label={Text("Reps")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),modifier=Modifier.fillMaxWidth().testTag("edit-reps")) }
        else { OutlinedTextField(distance,{distance=it},label={Text("Distance")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal));UnitPicker(unit,{unit=it});OutlinedTextField(seconds,{seconds=it},label={Text("Seconds")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal)) }
        if(showSetNote) OutlinedTextField(note,{note=it.take(10000)},label={Text("Set note")},modifier=Modifier.fillMaxWidth(),maxLines=3)
        else TextButton(onClick={showSetNote=true}){Text("Add note")}
        TextButton(onClick={settings=!settings}){Text("Set options")}
        if(settings) { if(session.local!=null)LoadModePicker(mode,{mode=it},!busy);if(set==null)TextButton(onClick={cardio=!cardio}){Text(if(cardio)"Strength" else "Distance / time")};if(hasPlan&&exercise.entryId!=null&&!cardio)TextButton(onClick={model.applyRemainingWeight(exercise.entryId,if(weight.isBlank())"" else "$weight kg")},enabled=!busy){Text("Apply weight to remaining sets")} }
        if (set!=null) TextButton(onClick={onDelete(set)},enabled=!busy) { Text("Delete set",color=MaterialTheme.colorScheme.error) }
        error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
    }},confirmButton={TextButton(onClick={
        try {
            if (model.saveLoggerSet(session,exercise,set,weight,reps,mode,distance,unit,seconds,note,cardio)) onClose()
        }catch(e:Exception){error=e.message}
    },enabled=!busy){Text(if(set==null)"Complete set" else "Save changes")}},dismissButton={TextButton(onClick=onClose,enabled=!busy){Text("Cancel")}})
}
