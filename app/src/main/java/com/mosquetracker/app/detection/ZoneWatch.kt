package com.mosquetracker.app.detection

import android.content.Context
import com.mosquetracker.app.data.repository.AttendanceRepository
import com.mosquetracker.app.data.repository.MosqueRepository
import com.mosquetracker.app.model.LocationSample
import com.mosquetracker.app.notifications.Notifier
import com.mosquetracker.app.work.VerificationWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A departure the software watch is timing while the mosque's visit stays open.
 *
 * [startedAtMillis] is when usable fixes first put the phone outside the drawn circle, and
 * [dwellMillis] is [PresenceRules.exitDwellMillis] for the latest usable reading: the minute a
 * rim reading has to hold, or the 20 s a clear departure needs. The Home pill counts down to
 * [deadlineMillis], and the low-priority notification counts down with it, so the time on screen
 * is exactly the time the watch is waiting out.
 */
data class PendingExit(
    val mosqueId: Long,
    val mosqueName: String,
    val startedAtMillis: Long,
    val dwellMillis: Long,
) {
    val deadlineMillis: Long get() = startedAtMillis + dwellMillis
}

/**
 * Software watch over the live GPS stream — the tier that notices the zone crossings the OS fence
 * misses.
 *
 * The fence is cheap but event-driven: it reports the crossings the platform believes in, and a
 * phone standing on the rim of a drawn circle can have its arrival rejected once and then never
 * hear about that mosque again for the whole visit (see [DetectionPipeline.watchTransition]). This
 * watch instead runs every usable fix past the saved mosques, so the routine follows the same
 * readings that paint the map's circle red.
 *
 * Arrival is immediate. Departure has to last (see [PresenceRules.departureConfirmed]): a fix
 * clearly outside the circle — past the release margin, or past its own error — ends the visit
 * after [PresenceRules.EXIT_DWELL_MILLIS], and one that never got clear of the circle ends it after
 * [PresenceRules.OUTSIDE_CIRCLE_EXIT_MILLIS]. Either way a single stray reading never un-mutes the
 * phone in the middle of a prayer. While one of those waits is running, [pendingExits] carries the
 * deadline to the Home countdown and a low-priority notification counts down with it. Passes are
 * serialized: fixes can come from more than one collector.
 */
@Singleton
class ZoneWatch @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mosqueRepository: MosqueRepository,
    private val attendanceRepository: AttendanceRepository,
    private val notifier: Notifier,
) {
    private val mutex = Mutex()
    private val lastAttemptAt = mutableMapOf<Long, Long>()

    /** When usable fixes first put the phone outside each mosque's drawn circle. */
    private val outsideSince = mutableMapOf<Long, Long>()

    /** Departures being timed right now, keyed by mosque. Drives the Home pill countdown. */
    private val _pendingExits = MutableStateFlow<Map<Long, PendingExit>>(emptyMap())
    val pendingExits: StateFlow<Map<Long, PendingExit>> = _pendingExits.asStateFlow()

    /** Exit notifications already posted, so a fix that changes nothing does not rewrite them. */
    private val postedExits = mutableMapOf<Long, PendingExit>()

    /**
     * Runs one watch pass over [fix]. Safe to call on every fix; most passes do nothing.
     *
     * @return the pace the next fix should come at. Even a fix too rough to decide on still says
     * roughly how far away the mosques are, so it still sets the pace.
     */
    suspend fun onFix(fix: LocationSample): WatchCadence = mutex.withLock {
        val now = System.currentTimeMillis()
        val usable = PresenceRules.isUsable(fix, now)

        val open = attendanceRepository.openVisitMosqueIds()
        // Start from the previous map: a reading too rough to decide on must not erase a countdown
        // a previous usable fix started.
        val pending = _pendingExits.value.toMutableMap()
        val seen = mutableSetOf<Long>()
        var nearestEdge: Double? = null
        mosqueRepository.all().forEach { mosque ->
            seen += mosque.id
            if (!mosque.trackingEnabled) {
                outsideSince.remove(mosque.id)
                pending.remove(mosque.id)
                return@forEach
            }

            val distance = Haversine.distanceMeters(
                fix.latitude,
                fix.longitude,
                mosque.latitude,
                mosque.longitude,
            )
            val edge = distance - DetectionPipeline.zoneRadiusMeters(mosque.geofenceRadius)
            nearestEdge = nearestEdge?.let { minOf(it, edge) } ?: edge
            if (!usable) return@forEach

            // The clock runs from the drawn circle, not from the release margin: a phone parked on
            // the rim is outside the circle too, and that is the case the long wait exists for.
            if (DetectionPipeline.isInsideZone(distance, mosque.geofenceRadius)) {
                outsideSince.remove(mosque.id)
                pending.remove(mosque.id)
            } else {
                outsideSince.getOrPut(mosque.id) { now }
                // A countdown means the app is about to close a visit: without one open there is
                // nothing to confirm, however long the phone stays outside.
                val dwell = if (mosque.id in open) {
                    PresenceRules.exitDwellMillis(distance, mosque.geofenceRadius, fix.accuracyMeters)
                } else {
                    null
                }
                if (dwell == null) {
                    pending.remove(mosque.id)
                } else {
                    pending[mosque.id] = PendingExit(
                        mosqueId = mosque.id,
                        mosqueName = mosque.name,
                        startedAtMillis = outsideSince.getValue(mosque.id),
                        dwellMillis = dwell,
                    )
                }
            }

            val transition = DetectionPipeline.watchTransition(
                distanceMeters = distance,
                configuredRadiusMeters = mosque.geofenceRadius,
                hasOpenVisit = mosque.id in open,
                accuracyMeters = fix.accuracyMeters,
                outsideForMillis = outsideSince[mosque.id]?.let { now - it },
            )
            if (transition == null) return@forEach

            if (now - (lastAttemptAt[mosque.id] ?: 0L) < ATTEMPT_COOLDOWN_MILLIS) return@forEach
            lastAttemptAt[mosque.id] = now
            outsideSince.remove(mosque.id)
            pending.remove(mosque.id)
            // The fix travels with the request: the reading that decides an arrival is the reading
            // that records it, instead of one taken again a moment later somewhere else.
            VerificationWorker.enqueue(context, mosque.id, transition, TriggerSource.WATCH, fix)
        }
        // A visit that closed, or a mosque that no longer exists, stops being timed at once.
        pending.keys.retainAll(seen.intersect(open))
        publishPendingExits(pending)
        WatchCadence.choose(hasOpenVisit = open.isNotEmpty(), nearestEdgeMeters = nearestEdge)
    }

    /** Stops timing a departure whose visit no longer waits on the watch. */
    suspend fun dismiss(mosqueId: Long) = mutex.withLock {
        outsideSince.remove(mosqueId)
        publishPendingExits(_pendingExits.value - mosqueId)
    }

    /** Stops timing every departure, for when detection is switched off. */
    suspend fun dismissAll() = mutex.withLock {
        outsideSince.clear()
        lastAttemptAt.clear()
        publishPendingExits(emptyMap())
    }

    /**
     * Publishes the countdown state and keeps the "leaving" notifications in step: one per timed
     * mosque, refreshed only when the name or the deadline changed, and removed the moment the
     * departure is no longer being timed.
     */
    private fun publishPendingExits(pending: Map<Long, PendingExit>) {
        _pendingExits.value = pending

        postedExits.keys.toList().forEach { mosqueId ->
            val exit = pending[mosqueId]
            if (exit == null) {
                postedExits.remove(mosqueId)
                notifier.cancelExitPending(mosqueId)
            } else if (postedExits[mosqueId] != exit) {
                postedExits[mosqueId] = exit
                notifier.notifyExitPending(mosqueId, exit.mosqueName, exit.deadlineMillis)
            }
        }
        pending.values.forEach { exit ->
            if (exit.mosqueId !in postedExits) {
                postedExits[exit.mosqueId] = exit
                notifier.notifyExitPending(exit.mosqueId, exit.mosqueName, exit.deadlineMillis)
            }
        }
    }

    private companion object {
        /** Gap kept between two passes for the same mosque while a decision is still settling. */
        const val ATTEMPT_COOLDOWN_MILLIS = 10_000L
    }
}
