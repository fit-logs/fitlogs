package com.example.fitnotes.data

import java.util.Locale

private enum class BodyArea { BACK, LATS, CHEST, SHOULDERS, REAR_DELTS, BICEPS, TRICEPS, FOREARMS, CORE, LEGS, QUADS, HAMSTRINGS, GLUTES, CALVES }
private enum class PullSlot { VERTICAL, ROW, REAR_DELT, CURL }

private val nonWord = Regex("[^\\p{L}\\p{N}]+")

private fun normalizedWords(value: String) = value.lowercase(Locale.ROOT)
    .replace(nonWord, " ").trim()

private fun String.hasPhrase(phrase: String) = " $phrase " in " $this "
private fun String.hasAny(vararg words: String) = words.any { hasPhrase(it) }

private val bodyQueries = mapOf(
    BodyArea.BACK to listOf("back", "upper back"),
    BodyArea.LATS to listOf("lat", "lats"),
    BodyArea.CHEST to listOf("chest", "pec", "pecs", "pectorals"),
    BodyArea.SHOULDERS to listOf("shoulder", "shoulders", "delt", "delts", "deltoids"),
    BodyArea.REAR_DELTS to listOf("rear delt", "rear delts", "rear shoulder", "rear shoulders"),
    BodyArea.BICEPS to listOf("bicep", "biceps"),
    BodyArea.TRICEPS to listOf("tricep", "triceps"),
    BodyArea.FOREARMS to listOf("forearm", "forearms"),
    BodyArea.CORE to listOf("core", "abs", "abdominals", "abdominal"),
    BodyArea.LEGS to listOf("leg", "legs", "lower body"),
    BodyArea.QUADS to listOf("quad", "quads", "quadriceps"),
    BodyArea.HAMSTRINGS to listOf("hamstring", "hamstrings"),
    BodyArea.GLUTES to listOf("glute", "glutes", "butt"),
    BodyArea.CALVES to listOf("calf", "calves"),
)
private val broadQueries = mapOf("arm" to setOf(BodyArea.BICEPS, BodyArea.TRICEPS, BodyArea.FOREARMS),
    "arms" to setOf(BodyArea.BICEPS, BodyArea.TRICEPS, BodyArea.FOREARMS))
private val bodyQueryIndex = bodyQueries.flatMap { (area, keys) -> keys.map { it to setOf(area) } }.toMap() + broadQueries

fun isPullWorkout(title: String) = normalizedWords(title).let {
    it.hasPhrase("pull day") || (it.startsWith("pull ") && !it.startsWith("pull up")) ||
        it in setOf("pull", "upper pull", "back and biceps", "back biceps")
}

private data class ExerciseClassification(val areas: Set<BodyArea>, val pullSlot: PullSlot?)

private fun classify(names: List<String>, category: String): ExerciseClassification {
    val tag = normalizedWords(category)
    val namesNormalized = names.map(::normalizedWords)
    fun has(vararg words: String) = namesNormalized.any { it.hasAny(*words) }
    if (tag.hasAny("cardio", "aerobic") || has("rowing", "ergometer")) {
        return ExerciseClassification(emptySet(), null)
    }
    val rearDelt = has("rear delt", "rear delts", "face pull", "face pulls", "reverse fly", "reverse flye", "reverse pec deck")
    val vertical = !has("triceps", "pushdown", "pressdown") &&
        has("pull up", "pull ups", "pullup", "pullups", "chin up", "chin ups", "chinup", "chinups", "pulldown", "pulldowns", "pull down", "pull downs", "lat pull in")
    val row = has("row", "rows") && !has("upright row", "upright rows")
    val hamstrings = has("leg curl", "leg curls", "hamstring curl", "hamstring curls", "nordic curl", "romanian deadlift", "rdl")
    val forearms = has("wrist curl", "wrist curls", "reverse wrist curl")
    val curl = !hamstrings && !forearms && has("curl", "curls")
    val triceps = has("triceps", "tricep", "pushdown", "pressdown", "push down", "press down", "skull crusher", "skull crushers")
    val quads = has("squat", "squats", "leg press", "leg extension", "lunge", "lunges", "step up")
    val glutes = has("hip thrust", "hip thrusts", "glute bridge", "glute bridges", "hip abduction", "hip abductor", "romanian deadlift")
    val calves = has("calf raise", "calf raises", "calf press")
    val importedAreas = bodyQueryIndex[tag].orEmpty()
    val areas = buildSet {
        addAll(importedAreas)
        if (row || vertical) add(BodyArea.BACK)
        if (vertical) add(BodyArea.LATS)
        if (rearDelt) { add(BodyArea.SHOULDERS); add(BodyArea.REAR_DELTS) }
        if (curl) add(BodyArea.BICEPS)
        if (triceps) add(BodyArea.TRICEPS)
        if (forearms) add(BodyArea.FOREARMS)
        if (!rearDelt && has("bench press", "chest press", "chest fly", "cable fly", "machine fly", "pec deck", "push up", "push ups")) add(BodyArea.CHEST)
        if (has("shoulder press", "overhead press", "military press", "arnold press", "lateral raise", "lateral raises", "front raise", "upright row")) add(BodyArea.SHOULDERS)
        if (has("plank", "planks", "crunch", "crunches", "leg raise", "leg raises", "dead bug", "ab wheel", "pallof press")) add(BodyArea.CORE)
        if (quads) add(BodyArea.QUADS)
        if (hamstrings) add(BodyArea.HAMSTRINGS)
        if (glutes) add(BodyArea.GLUTES)
        if (calves) add(BodyArea.CALVES)
        if (any { it in setOf(BodyArea.QUADS, BodyArea.HAMSTRINGS, BodyArea.GLUTES, BodyArea.CALVES) }) add(BodyArea.LEGS)
    }
    val pullSlot = when {
        rearDelt -> PullSlot.REAR_DELT
        vertical -> PullSlot.VERTICAL
        row -> PullSlot.ROW
        curl -> PullSlot.CURL
        else -> null
    }
    return ExerciseClassification(areas, pullSlot)
}

private fun isGoodPullSuggestion(exercise: Exercise): Boolean {
    val name = normalizedWords(exercise.name)
    // Preserve the app's existing preference for supported rows on suggested plans.
    return !name.hasAny("barbell row", "barbell rows", "bent over row", "bent over rows", "pendlay row", "pendlay rows") ||
        name.hasAny("chest supported", "seated", "machine")
}

/** Offline and read-only. Suggestions never add to or alter a workout. */
class ExerciseDiscovery(
    exercises: List<Exercise>, aliases: List<ExerciseAlias>, categories: Map<String, String>,
) {
    private val aliasesById = aliases.groupBy(ExerciseAlias::exerciseId)
    private val categoriesById = exercises.associate { it.id to (categories[it.nameKey]
        ?: aliasesById[it.id].orEmpty().firstNotNullOfOrNull { alias -> categories[alias.nameKey] }).orEmpty() }
    private val classificationById = exercises.associate { exercise ->
        exercise.id to classify(listOf(exercise.name) + aliasesById[exercise.id].orEmpty().map(ExerciseAlias::name),
            categoriesById.getValue(exercise.id))
    }

    fun category(exercise: Exercise): String = categoriesById[exercise.id].orEmpty()

    fun hasPullContext(alreadyAdded: Set<Long>): Boolean {
        val classes = alreadyAdded.mapNotNull(classificationById::get)
        return classes.isNotEmpty() && classes.all { it.pullSlot != null } &&
            classes.mapNotNull { it.pullSlot }.distinct().size >= 2
    }

    fun score(query: String, exercise: Exercise): Double? {
        val q = normalizedWords(query)
        val group = classificationById.getValue(exercise.id)
        if (q in setOf("pull", "pull day", "pull workout")) return if (group.pullSlot != null) 10.0 else null
        val areas = bodyQueryIndex[q] ?: bodyQueryIndex[q.removeSuffix(" exercises").removeSuffix(" workout")]
        if (areas != null) return if (group.areas.any { it in areas }) 10.0 else null
        return (listOf(exercise.name, exercise.nameKey, category(exercise)) +
            aliasesById[exercise.id].orEmpty().map(ExerciseAlias::name)).mapNotNull { fuzzyMatchScore(query, it) }.maxOrNull()
    }

    fun pullSuggestions(exercises: List<Exercise>, alreadyAdded: Set<Long>, recent: List<String>): List<Exercise> {
        val covered = alreadyAdded.mapNotNull { classificationById[it]?.pullSlot }.toSet()
        val recentRank = recent.withIndex().associate { (index, key) -> key to index }
        return exercises.asSequence().filter { it.id !in alreadyAdded && isGoodPullSuggestion(it) }
            .mapNotNull { exercise -> classificationById[exercise.id]?.pullSlot?.let { it to exercise } }
            .filter { (slot, _) -> slot !in covered }
            .groupBy({ it.first }, { it.second })
            .let { choices -> PullSlot.entries.mapNotNull { slot ->
                choices[slot]?.minWithOrNull(compareBy<Exercise> {
                    recentRank[it.nameKey] ?: Int.MAX_VALUE
                }.thenBy { it.nameKey })
            } }
    }
}
