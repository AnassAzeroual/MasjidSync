package com.mosquetracker.app.data.prefs

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The snapshot is what makes exit restore exact. These cases pin the merge rule that lets a later
 * arrival (or an access grant) complete a snapshot captured without DND / WRITE_SETTINGS, without
 * ever overwriting a value that was already captured.
 */
class RoutineSnapshotTest {

    @Test
    fun fillGapsKeepsCapturedValuesAndOnlyFillsUnsetFields() {
        val stored = RoutineSnapshot(
            ringerMode = AudioManager.RINGER_MODE_VIBRATE,
            musicVolume = 5,
        )
        val fresh = RoutineSnapshot(
            ringerMode = AudioManager.RINGER_MODE_NORMAL,
            musicVolume = 0,
            alarmVolume = 6,
            dndFilter = AudioManager.RINGER_MODE_NORMAL,
        )

        val merged = stored.fillGaps(fresh, skipSystemVolume = false)

        assertEquals(AudioManager.RINGER_MODE_VIBRATE, merged.ringerMode)
        assertEquals(5, merged.musicVolume)
        assertEquals(6, merged.alarmVolume)
        assertEquals(AudioManager.RINGER_MODE_NORMAL, merged.dndFilter)
    }

    @Test
    fun fillGapsLeavesSystemVolumeAloneWhenTheRingModeOwnedIt() {
        val stored = RoutineSnapshot(systemVolume = RoutineSnapshot.UNSET)
        val fresh = RoutineSnapshot(systemVolume = 0)

        assertEquals(
            RoutineSnapshot.UNSET,
            stored.fillGaps(fresh, skipSystemVolume = true).systemVolume,
        )
        assertEquals(0, stored.fillGaps(fresh, skipSystemVolume = false).systemVolume)
    }

    @Test
    fun aSnapshotWithOnlyActionNamesHasNothingToRestore() {
        assertFalse(RoutineSnapshot(actions = setOf("SILENT_RINGER")).hasPendingRestore())
    }

    @Test
    fun aCapturedRingModeIsPendingUntilRestored() {
        assertTrue(RoutineSnapshot(ringerMode = AudioManager.RINGER_MODE_NORMAL).hasPendingRestore())
    }
}
