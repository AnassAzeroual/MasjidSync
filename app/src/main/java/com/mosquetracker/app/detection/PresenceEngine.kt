package com.mosquetracker.app.detection

import com.mosquetracker.app.data.prefs.SettingsStore
import com.mosquetracker.app.data.repository.AttendanceRepository
import com.mosquetracker.app.data.repository.MosqueRepository
import com.mosquetracker.app.location.LocationProvider
import com.mosquetracker.app.model.AlertMode
import com.mosquetracker.app.model.LocationSample
import com.mosquetracker.app.model.RoutineAction
import com.mosquetracker.app.notifications.Notifier
import com.mosquetracker.app.routine.RoutineCoordinator
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Who asked for a visit decision; it decides how much evidence the decision needs. */
enum class TriggerSource {
    /** The OS geofence. Carries no fix, so one is looked up. */
    FENCE,

    /** The software watch over live fixes. Its exits have already waited out the dwell. */
    WATCH,

    /** The user dragged a saved pin. */
    MOVE,

    /** The user saved a mosque. */
    SAVE,
}

/**
 * Opens and closes visits, then hands the routine to [RoutineCoordinator]. Decisions are taken one
 * at a time, so two triggers for one arrival (fence and watch) cannot both act on a stale view.
 */
@Singleton
class PresenceEngine @Inject constructor(
    private val mosqueRepository: MosqueRepository,
    private val attendanceRepository: AttendanceRepository,
    private val pipeline: DetectionPipeline,
    private val locationProvider: LocationProvider,
    private val coordinator: RoutineCoordinator,
    private val settingsStore: SettingsStore,
    private val notifier: Notifier,
    private val zoneWatch: ZoneWatch,
) {
    private val mutex = Mutex()

    /**
     * Opens a visit when a usable fix puts the phone inside the mosque's circle.
     *
     * The fix the trigger was decided on is the evidence when it is still usable: re-measuring with
     * a different reading is how a genuine arrival used to end in silence. Without one (fence
     * events, or a stale carried fix) the cached fix is tried, then a freshly requested one.
     *
     * @return true when the phone is inside and a visit is open.
     */
    suspend fun enter(mosqueId: Long, carried: LocationSample?): Boolean = mutex.withLock {
        // A watch fix or fence event already in flight when detection was switched off.
        if (!settingsStore.isMonitoringEnabled()) return@withLock false
        val mosque = mosqueRepository.getById(mosqueId) ?: return@withLock false
        // A fence can fire once after its mosque was untracked (removal races delivery).
        if (!mosque.trackingEnabled) return@withLock false

        val evidence = carried?.takeIf(::usable)
        var outcome = pipeline.verify(mosqueId, evidence ?: locationProvider.lastKnown()?.takeIf(::usable))
        if (!outcome.confirmed && evidence == null) {
            locationProvider.current()?.takeIf(::usable)?.let { outcome = pipeline.verify(mosqueId, it) }
        }
        if (!outcome.confirmed) return@withLock false

        val entry = attendanceRepository.recordEntry(mosqueId, method = outcome.method)
        // The notice belongs to the editable routine, so a paused routine must not post it. It is
        // also sent *after* the routine has run: posting it first made the arrival chime and buzz
        // play over a phone that was about to be silenced.
        val announce = entry.isNew && routineArmed(RoutineAction.ARRIVAL_NOTICE)
        coordinator.reconcile(newVisit = entry.isNew && mosque.alertMode == AlertMode.FULL_SILENT)
        if (announce) notifier.notifyEntry(mosqueId, mosque.name, outcome.method)
        true
    }

    /**
     * Closes the mosque's visit. Fence exits are re-checked first: a fresh, usable fix that puts the
     * phone back inside the circle overrules the platform. Watch exits and pin moves are trusted.
     */
    suspend fun exit(mosqueId: Long, source: TriggerSource): Boolean = mutex.withLock {
        if (!attendanceRepository.hasOpenVisit(mosqueId)) {
            // Nothing to close, but the routine may still be out of step (e.g. a lost exit).
            coordinator.reconcile()
            return@withLock false
        }
        val mosque = mosqueRepository.getById(mosqueId)
        if (source == TriggerSource.FENCE && mosque != null) {
            val distance = locationProvider.current()?.takeIf(::usable)?.let {
                Haversine.distanceMeters(it.latitude, it.longitude, mosque.latitude, mosque.longitude)
            }
            if (!PresenceRules.fenceExitConfirmed(distance, mosque.geofenceRadius)) return@withLock false
        }
        closeVisit(mosqueId, mosque?.name, announce = true)
        true
    }

    /** Ends a visit the user made moot (mosque untracked or removed). No notice is posted. */
    suspend fun endVisit(mosqueId: Long) = mutex.withLock {
        closeVisit(mosqueId, name = null, announce = false)
    }

    /** Ends every visit, for when detection is switched off: nothing would ever end them otherwise. */
    suspend fun endAllVisits() = mutex.withLock {
        zoneWatch.dismissAll()
        attendanceRepository.closeAllOpen()
        coordinator.reconcile()
    }

    private suspend fun closeVisit(mosqueId: Long, name: String?, announce: Boolean) {
        // The watch may still be counting this departure down; the visit is closing now, so the
        // countdown (and its notification) must not outlive it.
        zoneWatch.dismiss(mosqueId)
        val closed = attendanceRepository.recordExit(mosqueId)
        if (announce && closed > 0 && name != null && routineArmed(RoutineAction.EXIT_NOTICE)) {
            notifier.notifyExit(mosqueId, name)
        }
        coordinator.reconcile()
    }

    /** True when the routine gate is on and [action] is armed; a paused routine posts nothing. */
    private suspend fun routineArmed(action: RoutineAction): Boolean =
        settingsStore.isAutoSilentEnabled() && action in settingsStore.getRoutineActions()

    private fun usable(fix: LocationSample): Boolean =
        PresenceRules.isUsable(fix, System.currentTimeMillis())
}
