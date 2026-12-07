package com.example.fitnotes

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.espresso.Espresso
import com.example.fitnotes.data.Exercise
import com.example.fitnotes.ui.ExercisePicker
import com.example.fitnotes.ui.theme.FitNotesTheme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ExerciseDiscoveryInteractionTest {
    @get:Rule val ui = createComposeRule()
    private val exercises = listOf("Lat Pulldown", "Seated Cable Row", "Cable Face Pull", "Dumbbell Curl", "Leg Curl", "Bench Press")
        .mapIndexed { index, name -> Exercise(index + 1L, name, name.lowercase(Locale.ROOT)) }

    @Test fun pullDefaultsToSuggestionsAndBodySearchAddsOnlyTheChosenExercise() {
        var added: List<Long> = emptyList()
        ui.setContent {
            FitNotesTheme {
                ExercisePicker(exercises, setOf(1L), emptyList(), emptyMap(), false, {}, { added = it }, {},
                    workoutTitle = "Pull day")
            }
        }
        ui.onNodeWithText("Suggested for pull day").assertIsDisplayed()
        ui.onNodeWithText("Seated Cable Row").assertIsDisplayed()
        ui.onNodeWithText("Lat Pulldown").assertDoesNotExist()
        ui.onNodeWithText("Bench Press").assertDoesNotExist()
        assertEquals(emptyList<Long>(), added)
        ui.onNodeWithTag("exercise-search").performTextReplacement("chest")
        Espresso.closeSoftKeyboard()
        ui.onNodeWithText("Seated Cable Row").assertDoesNotExist()
        ui.onNodeWithText("Bench Press").assertIsDisplayed().performClick()
        ui.onNodeWithText("Add 1 exercise").performClick()
        ui.runOnIdle { assertEquals(listOf(6L), added) }
    }
}
