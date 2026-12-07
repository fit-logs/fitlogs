package com.example.fitnotes

import com.example.fitnotes.data.Exercise
import com.example.fitnotes.data.ExerciseAlias
import com.example.fitnotes.data.ExerciseDiscovery
import com.example.fitnotes.data.isPullWorkout
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class ExerciseDiscoveryTest {
    private fun exercise(id: Long, name: String) = Exercise(id, name, name.lowercase(Locale.ROOT))
    private val pulldown = exercise(1, "Lat Pulldown")
    private val cableRow = exercise(2, "Seated Cable Row")
    private val supportedRow = exercise(3, "Chest Supported Row")
    private val barbellRow = exercise(4, "Bent Over Barbell Row")
    private val facePull = exercise(5, "Cable Face Pull")
    private val curl = exercise(6, "Dumbbell Curl")
    private val legCurl = exercise(7, "Lying Leg Curl Machine")
    private val press = exercise(8, "Dumbbell Bench Press")
    private val imported = exercise(9, "My Gym's One")
    private val ergometer = exercise(10, "Row")
    private val upright = exercise(11, "Upright Row")
    private val all = listOf(pulldown, cableRow, supportedRow, barbellRow, facePull, curl, legCurl, press, imported, ergometer, upright)
    private val discovery = ExerciseDiscovery(all,
        listOf(ExerciseAlias(exerciseId = 9L, name = "Machine Special", nameKey = "machine special")),
        mapOf("machine special" to "Back", "row" to "Cardio"))
    private fun search(query: String) = all.filter { discovery.score(query, it) != null }

    @Test fun bodyPartSearchFindsExercisesWithoutThatWordInName() {
        assertEquals(listOf(pulldown, cableRow, supportedRow, barbellRow, imported), search(" BACK workout "))
        assertEquals(listOf(pulldown), search("lats"))
        assertEquals(listOf(facePull), search("rear-delts"))
        assertEquals(listOf(curl), search("biceps"))
        assertEquals(listOf(legCurl), search("hamstrings"))
        assertEquals(listOf(press), search("pecs"))
    }

    @Test fun exactAliasAndExistingFuzzyNameSearchStillWork() {
        assertEquals(listOf(imported), search("Machine Special"))
        assertTrue(pulldown in search("lpd"))
        assertTrue(barbellRow in search("pull day"))
        assertFalse(ergometer in search("pull day"))
        assertFalse(upright in search("pull day"))
        assertFalse(legCurl in search("pull day"))
    }

    @Test fun suggestionsPreferFamiliarMovesYetCoverDistinctGaps() {
        assertEquals(listOf(pulldown, supportedRow, facePull, curl),
            discovery.pullSuggestions(all, emptySet(), listOf(barbellRow.nameKey, supportedRow.nameKey)))
        assertEquals(listOf(facePull, curl),
            discovery.pullSuggestions(all, setOf(pulldown.id, cableRow.id), emptyList()))
        assertEquals(emptyList<Exercise>(), discovery.pullSuggestions(all, setOf(1L, 2L, 5L, 6L), emptyList()))
    }

    @Test fun contextRequiresExplicitPullTitleOrTwoDifferentPullMovements() {
        assertTrue(isPullWorkout("Day 2: Pull Day"))
        assertTrue(isPullWorkout("Pull + Arms + Abs"))
        assertTrue(isPullWorkout("Back & Biceps"))
        assertFalse(isPullWorkout("Push Workout"))
        assertFalse(isPullWorkout("Pull-up Practice"))
        assertFalse(discovery.hasPullContext(setOf(cableRow.id, supportedRow.id)))
        assertFalse(discovery.hasPullContext(setOf(pulldown.id, cableRow.id, press.id)))
        assertTrue(discovery.hasPullContext(setOf(pulldown.id, cableRow.id)))
    }
}
