package com.mosquetracker.app.routine

import android.app.NotificationManager
import android.content.ContentResolver
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import com.mosquetracker.app.data.prefs.RoutineSnapshot
import com.mosquetracker.app.data.prefs.SettingsStore
import com.mosquetracker.app.model.ActionPhase
import com.mosquetracker.app.model.RoutineAction
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs the user's routine: applies the armed on-arrival actions, then puts every changed
 * setting back on exit. The pre-arrival state is snapshotted the first time and kept in
 * DataStore, so a visit that outlives the process still restores cleanly.
 *
 * Each action is best-effort: an action whose special access was revoked, or that the OEM
 * refuses, is skipped and simply left out of the snapshot.
 */
@Singleton
class RoutineEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsStore: SettingsStore,
) {
    private val contentResolver: ContentResolver get() = context.contentResolver

    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val notificationManager: NotificationManager? =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private val cameraManager: CameraManager? =
        context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    /** Do Not Disturb access — required by every ring-mode and interruption-filter change. */
    val dndAccessGranted: Boolean
        get() = notificationManager?.isNotificationPolicyAccessGranted == true

    /** "Modify system settings" — required by brightness, timeout and rotation changes. */
    val writeSettingsGranted: Boolean
        get() = Settings.System.canWrite(context)

    /** True while the routine has changed something that has not been put back yet. */
    suspend fun isActive(): Boolean =
        settingsStore.readRoutineSnapshot()?.hasPendingRestore() == true

    /**
     * Applies [actions]' on-arrival half. The snapshot is taken once: a repeated ENTER while the
     * user is still inside must not overwrite the real pre-arrival state with the already-changed one.
     *
     * @return true when at least one action actually landed.
     */
    suspend fun apply(actions: Set<RoutineAction>): Boolean {
        val wanted = actions.filterTo(mutableSetOf()) { it.phase == ActionPhase.ON_ARRIVAL }
        if (wanted.isEmpty()) return false

        val existing = settingsStore.readRoutineSnapshot()
        val fresh = captureSnapshot(wanted)
        // A later arrival — or an access grant since the last one — can capture what the first
        // attempt could not, so the snapshot never stays permanently incomplete.
        val snapshot = existing?.fillGaps(
            fresh = fresh,
            skipSystemVolume = existing.actions.any(RoutineAction.RINGER_ACTION_NAMES::contains),
        ) ?: fresh
        settingsStore.writeRoutineSnapshot(
            snapshot.copy(
                actions = wanted.mapTo(mutableSetOf()) { it.name },
                dndGranted = dndAccessGranted,
                writeSettingsGranted = writeSettingsGranted,
            ),
        )

        val changed = applyOnArrival(wanted)
        // Nothing landed (all access revoked, or no hardware): do not leave a false snapshot behind.
        if (!changed && existing == null) settingsStore.clearRoutineSnapshot()
        return changed
    }

    /**
     * Runs [actions]' on-exit half. Only the parts the user left enabled are restored; anything
     * still pending stays in the snapshot so [restoreNow] can finish the job later. The restored
     * parts also leave the snapshot's applied list, so a later apply knows to run them again.
     */
    suspend fun revert(actions: Set<RoutineAction>): Boolean {
        val snapshot = settingsStore.readRoutineSnapshot() ?: return false
        val wanted = actions.filterTo(mutableSetOf()) { it.phase == ActionPhase.ON_EXIT }
        var remaining = snapshot

        // A part is only dropped from the snapshot when the platform actually took the value back.
        // A refused write (for example, leaving silent while DND access is revoked) stays pending,
        // so the next reconcile — or Restore now — can finish it instead of losing it for good.
        if (RoutineAction.RESTORE_SOUND in wanted && restoreSound(snapshot)) {
            remaining = remaining.withoutSound()
        }
        if (RoutineAction.RESTORE_DEVICE in wanted && restoreDevice(snapshot)) {
            remaining = remaining.withoutDevice()
        }

        if (remaining.hasPendingRestore()) {
            settingsStore.writeRoutineSnapshot(remaining)
        } else {
            settingsStore.clearRoutineSnapshot()
        }
        return true
    }

    /** Force-restores everything still pending, ignoring the exit toggles. The safety valve. */
    suspend fun restoreNow(): Boolean {
        val snapshot = settingsStore.readRoutineSnapshot() ?: return false
        val soundRestored = restoreSound(snapshot)
        val deviceRestored = restoreDevice(snapshot)
        var remaining = snapshot
        if (soundRestored) remaining = remaining.withoutSound()
        if (deviceRestored) remaining = remaining.withoutDevice()
        if (remaining.hasPendingRestore()) {
            settingsStore.writeRoutineSnapshot(remaining)
        } else {
            settingsStore.clearRoutineSnapshot()
        }
        return soundRestored && deviceRestored
    }

    private fun RoutineSnapshot.withoutSound(): RoutineSnapshot = copy(
        actions = actions - SOUND_ACTION_NAMES,
        ringerMode = RoutineSnapshot.UNSET,
        musicVolume = RoutineSnapshot.UNSET,
        alarmVolume = RoutineSnapshot.UNSET,
        notificationVolume = RoutineSnapshot.UNSET,
        systemVolume = RoutineSnapshot.UNSET,
        dndFilter = RoutineSnapshot.UNSET,
    )

    private fun RoutineSnapshot.withoutDevice(): RoutineSnapshot = copy(
        actions = actions - DEVICE_ACTION_NAMES,
        brightness = RoutineSnapshot.UNSET,
        brightnessMode = RoutineSnapshot.UNSET,
        screenTimeout = RoutineSnapshot.UNSET,
        autoRotate = RoutineSnapshot.UNSET,
        flashlight = false,
    )

    // ---- On arrival -------------------------------------------------------

    private suspend fun applyOnArrival(wanted: Set<RoutineAction>): Boolean {
        var changed = false

        val audio = audioManager
        val currentRingMode = audio?.let(::actualRingMode)
        val ringTarget = currentRingMode?.let { ringTarget(wanted, dndAccessGranted, it) }

        // On this platform STREAM_SYSTEM and STREAM_NOTIFICATION are streams the ring mode
        // governs (the emulator reports 0x1a6; the S25 reports 0x126 — both include those bits).
        // Writing one of them re-derives the ring mode from the volume policy a moment later and
        // can quietly undo a silent ringer — this is the bug that made "Vibrate instead" appear to
        // beat "Silent ringer". When a ring-mode change is coming the mode already mutes those
        // streams, so those separate writes are both redundant and harmful: the ring mode stays
        // the last word. Media and alarm are not ring-affected and are still muted normally.
        val ringModeArmed = ringTarget != null

        // Volumes first: they are the cheap, order-independent part.
        if (audio != null) {
            mute(audio, wanted, RoutineAction.MUTE_MEDIA, AudioManager.STREAM_MUSIC) { changed = true }
            mute(audio, wanted, RoutineAction.MUTE_ALARM, AudioManager.STREAM_ALARM) { changed = true }
            if (!ringModeArmed) {
                mute(audio, wanted, RoutineAction.MUTE_NOTIFICATION, AudioManager.STREAM_NOTIFICATION) {
                    changed = true
                }
                mute(audio, wanted, RoutineAction.MUTE_SYSTEM, AudioManager.STREAM_SYSTEM) { changed = true }
            }
        }

        if (dndAccessGranted) {
            when {
                RoutineAction.DND_TOTAL_SILENCE in wanted ->
                    runCatching {
                        notificationManager?.setInterruptionFilter(
                            NotificationManager.INTERRUPTION_FILTER_NONE,
                        )
                    }.onSuccess { changed = true }

                RoutineAction.DND_ALARMS_ONLY in wanted ->
                    runCatching {
                        notificationManager?.setInterruptionFilter(
                            NotificationManager.INTERRUPTION_FILTER_ALARMS,
                        )
                    }.onSuccess { changed = true }
            }
        }

        if (RoutineAction.FLASHLIGHT_ON in wanted) {
            runCatching { setTorch(true) }.onSuccess { changed = true }
        }
        if (RoutineAction.VIBRATE_PULSE in wanted) {
            runCatching { pulse() }.onSuccess { changed = true }
        }

        if (writeSettingsGranted) {
            if (RoutineAction.MIN_BRIGHTNESS in wanted) {
                runCatching {
                    Settings.System.putInt(
                        contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                    )
                    Settings.System.putInt(
                        contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS,
                        MIN_BRIGHTNESS,
                    )
                }.onSuccess { changed = true }
            }
            if (RoutineAction.SHORT_SCREEN_TIMEOUT in wanted) {
                runCatching {
                    Settings.System.putInt(
                        contentResolver,
                        Settings.System.SCREEN_OFF_TIMEOUT,
                        SHORT_TIMEOUT_MILLIS,
                    )
                }.onSuccess { changed = true }
            }
            if (RoutineAction.LOCK_ROTATION in wanted) {
                runCatching {
                    Settings.System.putInt(
                        contentResolver,
                        Settings.System.ACCELEROMETER_ROTATION,
                        ROTATION_OFF,
                    )
                }.onSuccess { changed = true }
            }
        }

        // The ring mode goes on last and is re-asserted after a short settle gap. Writing a stream
        // the platform aliases onto the ring volume — STREAM_SYSTEM is aliased to STREAM_RING on
        // several builds — makes AudioService re-derive the ring mode from its volume policy a
        // moment later, which would quietly undo a silent ringer. Setting it here, then checking
        // again after the platform has settled, keeps the user's choice the one that sticks.
        if (audio != null && ringTarget != null) {
            val applied = setRingModeAndSettle(audio, ringTarget) ||
                // Silent can be refused outright (DND access revoked or an OEM policy): vibrate
                // is then the closest the platform allows, and it never rings.
                ringFallback(ringTarget)?.let { fallback -> setRingModeAndSettle(audio, fallback) } == true
            if (applied) changed = true
        }

        return changed
    }

    /**
     * Writes [target] to the ring mode and makes sure it survives the platform's own bookkeeping.
     *
     * Every attempt waits out the platform's asynchronous re-derivation before reading the mode,
     * and a mode that already reads back correctly is confirmed once more after an extra gap. That
     * second check catches a late override (a volume write aliasing onto the ringer stream, an
     * OEM's delayed policy update) that the old immediate re-read could not see. The return value
     * is the mode that actually stuck, not merely "the write call did not throw".
     */
    private suspend fun setRingModeAndSettle(audio: AudioManager, target: Int): Boolean {
        repeat(RING_MODE_ATTEMPTS) {
            runCatching { audio.ringerMode = target }
            delay(RING_MODE_SETTLE_MILLIS)
            if (actualRingMode(audio) != target) return@repeat
            delay(RING_MODE_CONFIRM_MILLIS)
            if (actualRingMode(audio) == target) return true
        }
        return actualRingMode(audio) == target
    }

    /**
     * The ringer mode the platform actually persisted.
     *
     * `AudioManager.getRingerMode()` can report the *effective* mode — with DND on it may read
     * SILENT while the stored mode is VIBRATE, and an OEM may lag a write — while the global
     * setting is what the system, the status bar and the next reconcile follow. The AudioManager
     * value is the fallback if the setting cannot be read.
     */
    private fun actualRingMode(audio: AudioManager): Int =
        runCatching { Settings.Global.getInt(contentResolver, Settings.Global.MODE_RINGER) }
            .getOrDefault(audio.ringerMode)

    private fun mute(
        audio: AudioManager,
        wanted: Set<RoutineAction>,
        action: RoutineAction,
        stream: Int,
        onSuccess: () -> Unit,
    ) {
        if (action !in wanted) return
        runCatching { audio.setStreamVolume(stream, 0, 0) }.onSuccess { onSuccess() }
    }

    // ---- Restore ----------------------------------------------------------

    /**
     * Puts the sound half back and reports whether every captured value landed. A false result
     * keeps that half in the snapshot, so a later pass can retry once access is available again.
     */
    private suspend fun restoreSound(snapshot: RoutineSnapshot): Boolean {
        var restored = true
        val audio = audioManager
        if (audio == null) {
            restored = snapshot.ringerMode == RoutineSnapshot.UNSET &&
                listOf(
                    snapshot.musicVolume,
                    snapshot.alarmVolume,
                    snapshot.notificationVolume,
                    snapshot.systemVolume,
                ).all { it == RoutineSnapshot.UNSET }
        } else {
            // Volumes first: they are the cheap, order-independent part.
            if (!restoreVolume(audio, AudioManager.STREAM_MUSIC, snapshot.musicVolume)) restored = false
            if (!restoreVolume(audio, AudioManager.STREAM_ALARM, snapshot.alarmVolume)) restored = false
            if (!restoreVolume(audio, AudioManager.STREAM_NOTIFICATION, snapshot.notificationVolume)) {
                restored = false
            }
            if (!restoreVolume(audio, AudioManager.STREAM_SYSTEM, snapshot.systemVolume)) restored = false
        }

        // The DND filter goes back before the ring mode. Turning DND off (or switching between
        // its levels) can move the ringer mode itself, which would silently undo the captured
        // mode if it were written first; the ring mode has to be the last word here too.
        if (snapshot.dndFilter != RoutineSnapshot.UNSET && !restoreDndFilter(snapshot.dndFilter)) {
            restored = false
        }

        if (audio != null && snapshot.ringerMode != RoutineSnapshot.UNSET) {
            val ringRestored = setRingModeAndSettle(audio, snapshot.ringerMode) ||
                // If the original mode can no longer be set (DND access was revoked, an OEM
                // refuses silent), vibrate beats leaving a phone that rings in the user's hand.
                ringFallback(snapshot.ringerMode)?.let { fallback ->
                    setRingModeAndSettle(audio, fallback)
                } == true
            if (!ringRestored) restored = false
        }
        return restored
    }

    /**
     * Maps the stored interruption filter back onto a known constant. An unknown value is treated
     * as already restored — it can only come from a hand-edited DataStore file — which keeps it
     * from reaching the system API.
     */
    private fun restoreDndFilter(stored: Int): Boolean {
        val filter = when (stored) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> NotificationManager.INTERRUPTION_FILTER_ALL
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> NotificationManager.INTERRUPTION_FILTER_ALARMS
            NotificationManager.INTERRUPTION_FILTER_NONE -> NotificationManager.INTERRUPTION_FILTER_NONE
            else -> return true
        }
        val manager = notificationManager ?: return false
        return runCatching { manager.setInterruptionFilter(filter) }.isSuccess
    }

    private fun restoreVolume(audio: AudioManager, stream: Int, volume: Int): Boolean {
        if (volume == RoutineSnapshot.UNSET) return true
        return runCatching { audio.setStreamVolume(stream, volume, 0) }.isSuccess
    }

    private fun restoreDevice(snapshot: RoutineSnapshot): Boolean {
        var restored = true
        if (!putSystemInt(Settings.System.SCREEN_BRIGHTNESS, snapshot.brightness)) restored = false
        if (!putSystemInt(Settings.System.SCREEN_BRIGHTNESS_MODE, snapshot.brightnessMode)) restored = false
        if (!putSystemInt(Settings.System.SCREEN_OFF_TIMEOUT, snapshot.screenTimeout)) restored = false
        if (!putSystemInt(Settings.System.ACCELEROMETER_ROTATION, snapshot.autoRotate)) restored = false
        if (snapshot.flashlight && runCatching { setTorch(false) }.isFailure) restored = false
        return restored
    }

    private fun putSystemInt(key: String, value: Int): Boolean {
        if (value == RoutineSnapshot.UNSET) return true
        // Without the grant the write cannot land; keeping the field pending lets a later grant
        // (or Restore now after the user grants it) finish the job instead of dropping it.
        if (!writeSettingsGranted) return false
        return runCatching { Settings.System.putInt(contentResolver, key, value) }.isSuccess
    }

    // ---- Snapshot ---------------------------------------------------------

    private fun captureSnapshot(actions: Set<RoutineAction>): RoutineSnapshot {
        val audio = audioManager
        val currentRingMode = audio?.let(::actualRingMode)
        val ringWrite = currentRingMode != null &&
            ringTarget(actions, dndAccessGranted, currentRingMode) != null
        // Selecting silent is itself a Do Not Disturb toggle on many builds: granting the app
        // policy access and calling setRingerMode(SILENT) can switch DND on for the visit. The
        // filter therefore has to be captured whenever silent (or a DND action) is armed — not
        // only for DND_ACTIONS — or the phone would be left on DND after the visit ends.
        val dndInvolved = dndAccessGranted &&
            (RoutineAction.SILENT_RINGER in actions || RoutineAction.DND_ACTIONS.any { it in actions })
        val ringerMayChange = ringWrite || dndInvolved
        return RoutineSnapshot(
            ringerMode = if (ringerMayChange) {
                currentRingMode ?: RoutineSnapshot.UNSET
            } else {
                RoutineSnapshot.UNSET
            },
            musicVolume = captureVolume(actions, RoutineAction.MUTE_MEDIA, AudioManager.STREAM_MUSIC),
            alarmVolume = captureVolume(actions, RoutineAction.MUTE_ALARM, AudioManager.STREAM_ALARM),
            // Skipped for the same reason the apply skips them: the ring-mode change owns these
            // streams, and putting the mode back makes them audible again without a volume write.
            notificationVolume = if (ringWrite) {
                RoutineSnapshot.UNSET
            } else {
                captureVolume(actions, RoutineAction.MUTE_NOTIFICATION, AudioManager.STREAM_NOTIFICATION)
            },
            systemVolume = if (ringWrite) {
                RoutineSnapshot.UNSET
            } else {
                captureVolume(actions, RoutineAction.MUTE_SYSTEM, AudioManager.STREAM_SYSTEM)
            },
            dndFilter = if (dndInvolved) {
                notificationManager?.currentInterruptionFilter ?: RoutineSnapshot.UNSET
            } else {
                RoutineSnapshot.UNSET
            },
            brightness = if (RoutineAction.MIN_BRIGHTNESS in actions && writeSettingsGranted) {
                systemInt(Settings.System.SCREEN_BRIGHTNESS)
            } else {
                RoutineSnapshot.UNSET
            },
            brightnessMode = if (RoutineAction.MIN_BRIGHTNESS in actions && writeSettingsGranted) {
                systemInt(Settings.System.SCREEN_BRIGHTNESS_MODE)
            } else {
                RoutineSnapshot.UNSET
            },
            screenTimeout = if (RoutineAction.SHORT_SCREEN_TIMEOUT in actions && writeSettingsGranted) {
                systemInt(Settings.System.SCREEN_OFF_TIMEOUT)
            } else {
                RoutineSnapshot.UNSET
            },
            autoRotate = if (RoutineAction.LOCK_ROTATION in actions && writeSettingsGranted) {
                systemInt(Settings.System.ACCELEROMETER_ROTATION)
            } else {
                RoutineSnapshot.UNSET
            },
            flashlight = RoutineAction.FLASHLIGHT_ON in actions,
        )
    }

    private fun captureVolume(
        actions: Set<RoutineAction>,
        action: RoutineAction,
        stream: Int,
    ): Int =
        if (action in actions) {
            audioManager?.getStreamVolume(stream) ?: RoutineSnapshot.UNSET
        } else {
            RoutineSnapshot.UNSET
        }

    private fun systemInt(key: String): Int =
        runCatching { Settings.System.getInt(contentResolver, key) }.getOrDefault(RoutineSnapshot.UNSET)

    // ---- Device helpers ---------------------------------------------------

    private fun setTorch(on: Boolean) {
        val manager = cameraManager ?: return
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            runCatching {
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }.getOrDefault(false)
        } ?: return
        manager.setTorchMode(cameraId, on)
    }

    private fun pulse() {
        val vibrator = vibrator() ?: return
        vibrator.vibrate(VibrationEffect.createOneShot(PULSE_MILLIS, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun vibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    companion object {
        /** Very dim, but never fully black — the user must still be able to read the screen. */
        private const val MIN_BRIGHTNESS = 24
        private const val SHORT_TIMEOUT_MILLIS = 15_000
        private const val ROTATION_OFF = 0
        private const val PULSE_MILLIS = 400L

        /** How many times the ring mode is written before giving up on it sticking. */
        private const val RING_MODE_ATTEMPTS = 3

        /** Gap allowed for the platform to re-derive the ring mode before it is checked again. */
        private const val RING_MODE_SETTLE_MILLIS = 250L

        /**
         * Extra gap before a ring mode that already reads back correctly is confirmed. Some builds
         * let AudioService re-derive the mode once more after the first read looked right.
         */
        private const val RING_MODE_CONFIRM_MILLIS = 350L

        private val SOUND_ACTION_NAMES: Set<String> =
            RoutineAction.SOUND_PROFILE.mapTo(mutableSetOf()) { it.name }

        private val DEVICE_ACTION_NAMES: Set<String> = setOf(
            RoutineAction.FLASHLIGHT_ON,
            RoutineAction.MIN_BRIGHTNESS,
            RoutineAction.SHORT_SCREEN_TIMEOUT,
            RoutineAction.LOCK_ROTATION,
        ).mapTo(mutableSetOf()) { it.name }

        /**
         * The ring mode the routine should try, or null when it should leave the ring mode alone.
         *
         * Silent beats vibrate whenever both are armed, and it is always attempted — even when
         * Do Not Disturb access looks missing. That check is only a hint: it can lag behind a grant,
         * and some OEMs report it differently from what the platform actually accepts, so the
         * engine writes silent and verifies the result. [ringFallback] is what happens when the
         * platform refuses it.
         *
         * Vibrate only has to respect one asymmetry: normal → vibrate is allowed without DND
         * access, but leaving silent is a DND toggle and is not, so a phone that is already silent
         * is left exactly as it is.
         */
        fun ringTarget(wanted: Set<RoutineAction>, dndGranted: Boolean, currentMode: Int): Int? {
            val silent = RoutineAction.SILENT_RINGER in wanted
            val vibrate = RoutineAction.VIBRATE_RINGER in wanted
            if (!silent && !vibrate) return null
            if (silent) return AudioManager.RINGER_MODE_SILENT
            return if (dndGranted || currentMode != AudioManager.RINGER_MODE_SILENT) {
                AudioManager.RINGER_MODE_VIBRATE
            } else {
                null
            }
        }

        /**
         * The best mode to use when [target] did not stick. Only silent has a fallback: vibrate
         * still stops a call from ringing and needs no special access. Every other target is left
         * as it is.
         */
        fun ringFallback(target: Int): Int? =
            if (target == AudioManager.RINGER_MODE_SILENT) AudioManager.RINGER_MODE_VIBRATE else null
    }
}
