package com.example.fitnotes

import com.example.fitnotes.data.LoadMode
import com.example.fitnotes.data.WorkoutSet
import com.example.fitnotes.ui.*
import org.junit.Assert.*
import org.junit.Test

class LoggerSavePreviewTest {
    private val old = NotebookSet("set:7", 50.0, 8, null, null, null, "",
        local = WorkoutSet(id = 7, entryId = 2, weightKg = 50.0, reps = 8, position = 0,
            targetId = 9, loadMode = LoadMode.EXTERNAL))

    @Test fun editShowsImmediatelyWhileStaleSnapshotKeepsOldValues() {
        val draft = strengthLoggerPreview(2, old, "55", "10", "last set", LoadMode.EXTERNAL)
        val pending = LoggerSavePreview("local:1", "entry:2", draft, old.key)
        assertEquals(listOf(draft), loggerRows(listOf(old), listOf(pending)))
        val committing = pending.copy(committedKey = old.key)
        assertFalse(committing.isObserved(listOf(old)))
        assertEquals(listOf(draft), loggerRows(listOf(old), listOf(committing)))
        val stored = draft.copy(local = draft.local!!.copy(completedAt = 5L))
        assertTrue(committing.isObserved(listOf(stored)))
        assertSame(stored, loggerRows(listOf(stored), listOf(committing)).single())
        // Removing the preview on a failed write restores the persisted set.
        assertEquals(listOf(old), loggerRows(listOf(old), emptyList()))
        assertEquals(9L, draft.local?.targetId)
    }

    @Test fun newIdenticalSetSurvivesAndDoesNotDuplicateAtRoomHandoff() {
        val previous = old.copy(local = old.local!!.copy(targetId = null))
        val draft = strengthLoggerPreview(2, null, "50", "8", "", LoadMode.EXTERNAL)
        val pending = LoggerSavePreview("local:1", "entry:2", draft, baselineKeys = setOf(previous.key))
        assertEquals(listOf(previous, draft), loggerRows(listOf(previous), listOf(pending)))
        val stored = draft.copy(key = "set:8", local = draft.local!!.copy(id = 8L, position = 1))
        assertEquals(listOf(previous, stored), loggerRows(listOf(previous, stored), listOf(pending)))
        assertEquals(listOf(previous, stored), loggerRows(listOf(previous, stored),
            listOf(pending.copy(committedKey = stored.key))))
    }

    @Test fun plannedResultUsesStableTargetAndRejectsInvalidValuesBeforeShowing() {
        val draft = strengthLoggerPreview(2, null, "80", "7", "", LoadMode.EXTERNAL, targetId = 10L)
        val pending = LoggerSavePreview("local:1", "entry:2", draft)
        assertTrue(pending.isVisible(listOf(old)))
        assertFalse(pending.isVisible(listOf(old, draft.copy(key = "set:12"))))
        assertThrows(IllegalArgumentException::class.java) {
            strengthLoggerPreview(2, null, "80", "0", "", LoadMode.EXTERNAL)
        }
    }

    @Test fun previewsRespectCardioAndUnspecifiedWeight() {
        val cardio = cardioLoggerPreview(2, null, "1.2", "km", "120", "")
        assertTrue(cardio.cardio)
        assertEquals("km", cardio.unit)
        assertEquals(120.0, cardio.seconds)
        val strength = strengthLoggerPreview(2, null, "50", "8", "", LoadMode.REPS_ONLY)
        assertNull(strength.weight)
        assertEquals(8, strength.reps)
        assertFalse(strength.local!!.weightSpecified)
    }
}
