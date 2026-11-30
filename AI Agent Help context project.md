# AI Agent Help — Project Context & Master Guide

**Project:** **MasjidSync** (display name; code namespace stays `com.mosquetracker.app`) — an
**offline-first Android app** that detects when you arrive at a mosque, silences the phone on
entry, restores it on exit, and logs your attendance. No account, no server. Detection, storage
and attendance logging are entirely on-device; only map tiles and the Aladhan prayer-time API touch
the network. Mosque creation is on Home, not Settings.

Read this file end-to-end before touching the code. It covers architecture, the detection pipeline,
engineering decisions and quirks, versioning, signing, build/verify commands, and the git workflow.

> **MAINTENANCE CONTRACT (mandatory):** This file is the project's living context. Every time the
> project changes — code, scripts, commands, versioning, signing, assets, structure, tooling,
> workflows, or any quirk/decision — update this file in the same pass (add, modify, or delete
> sections to match reality). Never let it go stale. **Never delete this file.**

---

## 1. LIVE SNAPSHOT (always re-verify — it drifts)

Run these first; they override anything below:

```powershell
cd C:\Users\devtips\Documents\MosqueTracker
git status --short
Select-String gradle\libs.versions.toml -Pattern 'agp|kotlin|ksp'
Select-String app\build.gradle.kts -Pattern 'versionCode|versionName|compileSdk|minSdk|targetSdk'
```

Snapshot at time of writing:

- Version: **`versionCode 1` / `versionName 0.1.0`**
- App id / namespace: **`com.mosquetracker.app`** (debug builds append `.debug`)
- SDK: `minSdk 26`, `compileSdk 37`, `targetSdk 37`
- Toolchain: AGP **9.4.1**, Gradle **9.6.0**, Kotlin (built-in via AGP) **2.2.10**, KSP **2.3.12**,
  Compose BOM **2026.09.00**
- Status: debug + release builds green, **142** unit tests pass, `lintDebug` exits 0
  (warnings only: version-currency + three pre-existing `ClickableViewAccessibility` in `HomeScreen`).
- **Routine hardening (2026-11-29, §5.36):** "silent not winning" fixed at its platform cause —
  `STREAM_NOTIFICATION` (not just `STREAM_SYSTEM`) is left to the ring mode, the ring mode is
  verified against `Settings.Global.MODE_RINGER`, the DND filter is captured whenever silent is
  armed and restored before the ring mode, failed restores stay pending and retry, a foreground
  resume reconciles so a mid-visit DND grant upgrades vibrate → silent, arrival notices post after
  the mute, and Home shows a paused-routine banner. Verified on `emulator-5554` (§8).
- Presence/routine work **merged into `main`** (`1f1a2aa`; phases 1–4):
  - Phase 1 — presence/routine rewrite: `PresenceEngine` + `RoutineCoordinator`/`RoutinePlanner`,
    vibrate fallback without DND, usable-fix rules + exit dwell (20 s clearly outside, 1 min outside
    the circle — §5.32), fence-exit re-check,
    monitoring-off closes visits (§5.27).
  - Phase 2 — the foreground service hosts an adaptive background watch (`WatchCadence`), guarded
    service starts, `ensureRunning` on app start, fences replaced (remove-then-add, nearest 100,
    `FenceStatus`), refresh worker obeys the switch, screen GPS tied to the lifecycle (§5.28).
  - Phase 3 — permission/status UI: notifications split from location, background location via the
    app settings page on Android 11+, Home pill driven by the open visit (confirming / weak GPS /
    detection off / leaving), "detection off" and "DND needed" banners, real fence status in
    Settings, Qibla rolls at midnight and shows tomorrow's Fajr after Isha (§5.29).
  - Phase 4 — hardening: no backup / device transfer, CSV formula defusing, one notification slot
    per mosque, docs drift fixed (§5.30).
  - **Verified on `emulator-5554` (2026-10-17), with the same build installed on the S25:** boundary
    sweep 90/95/99 m *Inside*, 101/105/110 m *Outside*, `GEOFENCE` arrival row from 250 m out;
    inside → ring, media and notification streams muted, entry notice in slot `visit-2`; 300 m out
    → streams restored, the same slot now reads "Left test2"; 110 m out → *Leaving zone ·
    confirming…* for ~2 s, then the re-checked fence `EXIT` closed the visit; Settings read
    "Watching 1 mosque zone(s) with Android geofences"; switching detection off inside → visit
    closed, sound restored, pill *Inside Zone · detection off* + "Detection is off" banner, its
    *Turn on* re-opened the visit and re-muted; Qibla footer names both sources, next prayer marked.
- Routine: **editable** (one switch per action, catalogue in `model/RoutineAction.kt`); a full
  armed entry→exit cycle is verified on-device, see §8.
- UI: **MasjidSync** Home map, History dashboard (§5.33), grouped Settings editor (§5.34),
  and mosque editor with a live radius preview. Earlier device verification is recorded in §8.
- Emulator: **working** (after the Media Foundation workaround, §8) — app installs and launches on
  `Medium_Phone`; core flows verified via `uiautomator` + screenshots, see §8.
- Map styles: **switchable** from the Home app bar — *Streets* (OpenStreetMap) and *Satellite*
  (Esri World Imagery), remembered across restarts (`map_layer` in DataStore). Verified on the
  emulator and on the S25; both layers' credit is drawn on the map as a tiny bottom-left label
  (§5.21).
- You-are-here: a **blue dot** at the live fix, added last to the overlay list so it draws over the
  pins; hidden until there is a fix and moved on every update. Its accuracy halo only appears when
  the fix is looser than the dot (~30 m) and is dropped above 200 m. Verified on the emulator
  (dot follows mock fixes, leaves and returns with them) and on the S25.
- Zone boundary: **centre-based rule** (accuracy does not widen the zone, §5.23). Unit-tested in
  `ZoneBoundaryTest` and measured on the emulator by `tools/zone-boundary-sweep.ps1`: a 100 m mosque
  reads *Inside* at 90/95/99 m, *Outside* at 101/105/110 m, and a `GEOFENCE` arrival row appeared on
  entry from 250 m out.
- Zone colour: the tracked zone whose circle covers the fix is drawn **red** (faint green wash
  otherwise) and the Home pill turns red with it, so the map, the badge and the arrival check all
  say the same thing. Same styling while placing a new zone. Verified on the S25 (red circle + red
  *Inside Zone* pill with the phone inside, green + grey *Outside Zone* after moving it away).
- Departure countdown: while the software watch holds an exit through its dwell, the Home pill reads
  *Leaving zone · confirming… 0:42* and a silent chronometer notification counts the same seconds
  down on the lock screen/shade (§5.37). It is derived from the same `PresenceRules.exitDwellMillis`
  the engine decides with, and is dismissed on re-entry, on confirmation, or when detection stops.
  Unit-tested (`PresenceRulesTest`); built and linted, not yet device-verified.
- Moving a mosque: **press and hold a saved pin, then drag it** — circle follows the finger, a chip
  reads the live distance / inside-outside, release saves the new position, re-registers the fence
  and runs the matching verification pass itself (§5.24). Verified on `emulator-5554` (grab offset
  exact: a 434 px drag landed within 9 m of the predicted distance, in both directions) and on the
  S25 (dragged onto the phone → red circle, arrival row, routine applied; dragged off → green,
  visit closed, routine restored; a pin dropped on the dot stays grabbable — the dot declines long
  presses, §5.26).
- Arrival is **watched**, foreground and background: `detection/ZoneWatch.kt` runs
  `DetectionPipeline.watchTransition` over every fix the detection service collects (and Home's,
  while it is open), and every trigger carries the
  fix it was decided on into `VerificationWorker` (dragged pin, fresh save, watch) — the reading
  that decides an arrival is the reading that records it. Fence events carry none and are verified
  against `lastKnown()`, then against one freshly requested fix. A visit is released only 25 m past
  the circle; a software arrival re-registers the fences so the platform owns the matching `EXIT`
  (§5.25). Verified on `emulator-5554`: 91 m inside a 100 m mosque → *Inside Zone*, row opened,
  media/alarm/notification muted, arrival notice; 236 m out → row closed and audio restored;
  **99 m inside a 100 m zone** — the rim case the fence alone used to swallow on the S25 — → row
  opened and muted. Same build installed on the S25.

---

## 2. REPOSITORY

- Repo root / only module host: `C:\Users\devtips\Documents\MosqueTracker` (its **own** git repo,
  branch `main`). It is **not** inside and **not** related to the sibling `Gharib_Qoran_App` repo.
- Single Gradle module: `:app`. Version catalog: `gradle/libs.versions.toml`.
- Remote: **`origin` → `https://github.com/AnassAzeroual/MasjidSync.git`** (public, branch `main`).
  No CI configured. Pushing uses the Git Credential Manager credential for `AnassAzeroual`; `gh`
  CLI is **not** installed.

---

## 3. ENVIRONMENT (Windows, PowerShell)

| Tool | Path | Notes |
|---|---|---|
| JDK | `C:\Program Files\Android\Android Studio\jbr` | **not on PATH** — set `JAVA_HOME` before every Gradle call |
| Gradle | `.\gradlew.bat` | wrapper; Gradle 9.6.0 distribution is cached locally |
| Android SDK | `C:\Users\devtips\AppData\Local\Android\Sdk` | referenced from `local.properties` (gitignored) |
| build-tools | `...\build-tools\36.0.0\` | `aapt2`, `apksigner` live here |
| adb | `...\platform-tools\adb.exe` | |
| Emulator | `...\emulator\emulator.exe` | works **after** the Media Foundation workaround — see §8 |
| keytool | `C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe` | ships with the Studio JBR |

---

## 4. ARCHITECTURE

Single-activity Jetpack Compose app, MVVM + Repository, Hilt DI, Room persistence, Coroutines/Flow.

```
MainActivity → MainScreen (bottom nav: Home / History / Settings)
```

### Screens

| # | Screen | Package |
|---|--------|---------|
| 1 | Home — map (opens on the last cached fix, follows the live fix until you pan; my-location resumes), blue you-are-here dot + accuracy halo at the live fix, basemap switcher in the app bar (Streets / Satellite), presence pill (§5.29), one status banner at a time, gold round + button bottom right, zone picker + editor sheet (tap pin, or touch-and-hold the map to drop one; radius slider only — new zones are auto-numbered "Mosque N", renamed in Settings; while the thumb is held the sheet fades to 5% with the slider at 50% so the circle can be watched) | `ui/home` |
| 2 | History — Today/week totals, seven-day chart, Today / This week / All time filters, per-mosque counts and detail sheets, day-grouped timeline, all-history CSV export | `ui/history` |
| 3 | Qibla — offline compass, prayer times (live Aladhan API when online, cached day, else solar math; rolls at midnight) + next-prayer countdown (tomorrow's Fajr after Isha), prayer silence buffer | `ui/qibla` |
| 4 | Settings — read-only routine overview, grouped arrival/exit action sheets, permission/recovery hints, saved mosque cards with tracking, Full routine / Notify only, rename and confirmed deletion; no add-mosque or global monitoring controls (§5.34) | `ui/settings` |

Shared: `ui/common` (`ScreenScaffold` surface-colored branded header, `MosquePickRequest` hand-off, `AppIcons`,
`Permissions` (`PermissionStatus` + `PermissionBanners`), `SystemSettings` (settings-page intents),
`SectionCard`/`KeyValueRow`/`EmptyState`/`AlertBanner`). The old `ui/dashboard` (list) and
`ui/mosques` packages were removed in the MasjidSync rebuild.

### GPS-only detection (two steps, no Wi-Fi/BLE)

| Step | Mechanism | Code |
|------|-----------|------|
| **1** | OS geofence `ENTER`/`EXIT` | `detection/GeofenceManager.kt`, `detection/GeofenceBroadcastReceiver.kt` |
| **2** | Haversine distance ≤ the mosque's own drawn circle | `detection/DetectionPipeline.kt`, `detection/Haversine.kt`, `detection/GeoUtils.kt` |

Flow: geofence transition → `GeofenceBroadcastReceiver` (trivial) → `VerificationWorker` (unique
chain per mosque, `APPEND_OR_REPLACE`) → `detection/PresenceEngine.kt` (serialized) runs the check →
`AttendanceRepository` writes the row → `Notifier` posts → `routine/RoutineCoordinator.kt`
reconciles the routine with its current owners via `RoutinePlanner` → `RoutineEngine` applies /
restores (§5.27). `monitoring/MonitoringController.kt` owns the foreground service (which also hosts
the background watch), geofence registration (**tracked mosques only**, nearest 100, reported as a
`FenceResult`), and the 15-minute `GeofenceRefreshWorker`. `detection/BootReceiver.kt`, the refresh
worker and `MainActivity.onStart` call `ensureRunning` to bring the service back (§5.28). Saving a
mosque runs the same pipeline immediately (`onMosqueAdded`), so the user gets an instant answer.

The zone itself is **centre-based**: `DetectionPipeline.isInsideZone(distance, radius)` compares the
reported position with the drawn circle and ignores the fix's accuracy, and the OS fence is registered
with that same radius — so an accuracy circle that merely *touches* the mosque circle is outside, and
raises no `ENTER` at all. Pinned by `ZoneBoundaryTest` (§6) and measurable on an emulator with
`tools/zone-boundary-sweep.ps1`.

The same rule paints the map: a tracked zone whose circle covers the fix is drawn **red** (green wash
otherwise), and the pill and the picker's circle follow it. Moving a saved pin (§5.24) runs the same
check by hand, because a re-registered fence only ever raises an `ENTER`:
`DetectionPipeline.moveTransition(distance, radius, hasOpenVisit)` decides which pass, if any, the
move needs.

What the fence cannot do is *keep* watching. Its reports are single readings taken at single moments,
so a phone sitting on the rim can lose an arrival to one disagreement and then never hear about that
mosque again for the visit. `detection/ZoneWatch.kt` therefore re-runs the same inside-test on every
fix the detection service collects (and Home's, while open) and carries that fix into the worker, so
the reading that decides an arrival is the reading that records it; the release side of the watch
waits for a departure to *hold* — 20 s once the fix is clearly outside (25 m, or the fix's own error
if larger), a full minute when it is only outside the drawn circle. Full
reasoning in §5.25, §5.27 and §5.28.

### The routine (grouped arrival and departure actions)

Settings groups the `model/RoutineAction.kt` catalogue into action sheets, with one switch per action
stored under `routine_actions`. The read-only overview summarizes tracked mosques and selected arrival
actions; saved mosque cards own individual tracking and arrival mode. The `auto_silent` preference is
still the routine gate, but its old switch and the global monitoring controls are no longer shown.
Existing values are preserved; a false `auto_silent` value exposes an explicit Resume routine action.
The prayer-silence feature reuses the routine's sound subset (`RoutineAction.SOUND_PROFILE`).

| Group | On arrival | Needs |
|---|---|---|
| Sound | Silent ringer, Vibrate instead (silent wins), Mute media, Mute alarm volume, Mute notification volume, Mute system sounds | DND access for silent; vibrate works without it |
| Focus | Do Not Disturb (total silence), Do Not Disturb (alarms only) | DND access |
| Device | Flashlight on, Vibrate once, Dim the screen, Shorten screen timeout, Lock rotation off | WRITE_SETTINGS for the display rows |
| Notice | Arrival notice | — |

On exit: `Restore sound` (ring mode + volumes + DND), `Restore device` (brightness, timeout,
rotation, flashlight), `Exit notice`. Restoring is per-part, so turning one off leaves that part
pending rather than silently dropping it, and Settings offers **Restore now** as a safety valve.

`routine/RoutineEngine.kt` snapshots the pre-arrival state once (not per ENTER) into
`routine_snapshot` and puts back exactly what it changed. Two hard-won quirks are baked in:

1. **The ring mode is written last and re-asserted.** `STREAM_SYSTEM` **and `STREAM_NOTIFICATION`**
   are streams the ring mode governs (`dumpsys audio` → `ringer mode affected streams = 0x1a6` on
   the emulator, `0x126` on the S25 — both include those bits), so zeroing either re-derives the
   ring mode from the volume policy a moment later and can undo a silent ringer. The `MUTE_SYSTEM`
   and `MUTE_NOTIFICATION` writes are therefore skipped whenever a ring-mode action is armed (the
   mode already mutes those streams), and `setRingModeAndSettle` re-checks the persisted
   `Settings.Global.MODE_RINGER` after a settle gap. The notification skip is the fix for "vibrate
   beat silent" (§5.36).
2. **Every action is best-effort.** Missing access, no flash unit, or an OEM refusal means the
   action is skipped, and the affected value is left out of the snapshot so nothing is restored to
   a value we never set. Silent is always attempted first even when DND access looks missing; if
   the platform refuses it, the engine falls back to **vibrate** (Android allows normal ↔ vibrate
   without DND), see §5.27 and §5.36. A restore the platform refuses keeps its part pending (§5.36).

Nothing calls `RoutineEngine.apply/revert` directly any more except `RoutineCoordinator`; Settings,
the presence engine, the prayer workers and the monitoring controller all call `reconcile()`.

Actions Android reserves for the system are not offered at all — the routine editor only lists
switches the app can actually flip, so nothing armed can silently fail to run.

### Database (Room, schema exported to `app/schemas/`, currently **v4**)

- **`mosques`**: `id`, `name`, `latitude`, `longitude`, `geofence_radius` (editor range 20–100 m,
  default 60), `tracking_enabled` (default 1), `alert_mode` (`FULL_SILENT` | `NOTIFY_ONLY`,
  default `FULL_SILENT`), `created_at`.
- **`attendance_logs`**: `id`, `mosque_id` (FK → `mosques.id`, `ON DELETE CASCADE`, indexed),
  `entry_time`, `exit_time` (nullable), `detection_method` (`GEOFENCE` | `MANUAL`;
  legacy `WIFI`/`BLE` rows fall back to `GEOFENCE` in History).
- Migrations: v1 → v2 drops the dead `wifi_bssid`/`ble_uuid` columns (table rebuild, data kept);
  v2 → v3 adds `tracking_enabled` (`ADD COLUMN`, safe on all API levels);
  v3 → v4 adds `alert_mode` (same pattern). All verified on-device against real data (see §8).

Column names intentionally mirror the original spec so the SQLite file is inspectable with `sqlite3`.

---

## 5. ENGINEERING DECISIONS & QUIRKS (read before editing)

1. **AGP 9 has built-in Kotlin.** Applying `org.jetbrains.kotlin.android` is an **error** — it is
   intentionally absent from the root build, `:app`, and the version catalog. The `kotlin = "2.2.10"`
   catalog entry pins the Compose compiler plugin and matches AGP's built-in KGP. **Do not re-add it.**
2. **AGP 9.4.1 + Gradle 9.6.0** are the pinned pair — AGP 9.4.0+ is the first to officially support
   `compileSdk 37`, and Gradle 9.6.0 is its minimum. Bumping one means bumping the other.
3. **Haversine runs in Kotlin, not SQLite** (documented deviation). Android's bundled SQLite has no
   `sin`/`cos`/`asin`, so `Haversine.kt` does the maths and `GeoUtils.kt` supplies a lat/lng
   bounding-box prefilter to keep candidate sets small.
4. **Icons are local `ImageVector`s** in `ui/common/AppIcons.kt` (built with `addPathNodes` from
   Material path data). The official `material-icons-core` / `-extended` artifacts are frozen at
   1.7.8 and unmaintained — do not add them. Map pins use the `mosque_pin.xml` vector drawable
   (green, on-brand); `ic_stat_mosque` serves notifications.
5. **AOSP has no first-party geofencing API**, so the geofence step uses Play Services' `GeofencingClient`.
6. **Hilt Compose entry point** is `androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel`
   (`hilt-lifecycle-viewmodel-compose`), not the older `hilt-navigation-compose` path.
7. **`-Xannotation-default-target=param-property`** is set in `:app`'s Kotlin options to adopt the
   future default for constructor-property annotations (clears KT-73255 warnings). Keep it.
8. **Lint suppressions are deliberate and commented:**
   - `@SuppressLint("MissingPermission")` on `Notifier.updateForeground` / `Notifier.notify` — every
     `manager.notify(...)` call is gated by the private `canPostNotifications()` check, which lint
     cannot see through.
   - `@SuppressLint("InlinedApi")` on `DetectionForegroundService.promote` —
     `FOREGROUND_SERVICE_TYPE_LOCATION` is inlined from API 29; `ServiceCompat.startForeground`
     swallows the type below 29, so it is safe on minSdk 26.
9. **Adaptive launcher icons live in `res/mipmap-anydpi/`** (not `-anydpi-v26`) because minSdk is 26
    and lint flags the redundant `-v26` qualifier. They reference `@drawable/ic_launcher_background`
    (forest `#155E4B`). The foreground is a mosque inside a phone with a mute symbol, also used for
    Android's monochrome icon layer. `ic_brand_mark` provides the compact in-app version; `ic_stat_mosque`
    is simplified for notifications and the Quick Settings tile. Launch backgrounds have light/dark resources.
10. Lint warnings that remain: the two informational version-currency notices
    (`AndroidGradlePluginVersion`, `NewerVersionAvailable`) — leave them unless deliberately
    upgrading — and three `ClickableViewAccessibility` on the map's pin-drag touch listener in
    `HomeScreen`.
11. **Bottom content floats over the map; there are no FABs.** Mosque creation is on Home only.
    Home's add action is a round gold **+** button at the bottom right (`AddMosqueButton`,
    a circular `IconButton`, grey while there is no fix). The map itself is nameless: markers carry
    no title/snippet, the details card and the drag read-out show coordinates, radius and distance
    only — the real name lives in Settings (§5.31). The editor sheet is deliberately non-modal: a
    scrim would swallow the map taps the
    zone picker needs. While the radius thumb is held the sheet fades to 5% opacity (container
    colour and chrome) with the slider block at 50%, so the circle being sized stays visible; each
    part carries its own alpha because layer alpha is clamped to 1 and cannot be divided out.
    The sheet has no name field: new mosques are numbered by `nextMosqueName` ("Mosque 1", …, one
    past the highest existing auto-name — `MosqueAutoNameTest`) and renamed from Settings
    (`SettingsViewModel.renameMosque`, display-only, no fence re-registration).
12. **osmdroid `Marker` needs an explicit app icon.** The shared default marker icon can go blank
    (and therefore untappable — hit-testing needs a drawn rect) after MapView detach/recycle cycles
    (`Marker.onDetach` nulls listeners and recycles the icon via `BitmapPool.asyncRecycle`). Every
    pin — picker and saved, tracked (full alpha) or not (dimmed) — therefore sets our own
    `mosque_pin` drawable in code at creation time. Never rely on the osmdroid default icon.
13. **Search needs the network; the toggle needs the DB.** `PlaceSearch` disables its field while
    `ConnectivityManager` reports no validated connection, and `Geocoder.isPresent()` gates the
    backend. Below API 33 the callback `Geocoder` API does not exist, so the blocking call runs on
    `Dispatchers.IO` under `@Suppress("DEPRECATION")` — a documented deviation (§10.6).
14. **Prayer silence is chained one-shots, not periodic.** `PrayerScheduler.scheduleNext` aims a
    silence + restore pair at the next ±buffer window (today, else tomorrow's Fajr); the restore
    worker chains the following window. Toggle-off cancels both. Refresh points: Qibla open,
    toggle/buffer change, boot. Overlap with a geofence-applied routine self-heals on the next
    ENTER (see `VerificationWorker` comment).
15. **The QS tile is a plain toggle.** `MonitoringTileService` (Hilt-injected `TileService`)
    flips monitoring and re-reads state every `onStartListening`; no unlock needed.
16. **CSV export uses the Storage Access Framework** (`CreateDocument`), so no storage permission
    is declared. Stats (streak included) are computed in Kotlin from the already-loaded history
    rows — no extra DAO queries. Cells go through `util/Csv.kt` (RFC 4180 quoting + formula
    defusing, `CsvTest`, §5.30).
17. **Prayer times prefer the Aladhan API, degrade gracefully.** `PrayerRepository` tries
    `timings/DD-MM-YYYY?latitude=..&longitude=..&method=21` (Morocco convention, matching local
    mosque timetables; plain HttpURLConnection + org.json, no new dependency), falls back to the
    same-day cache within 50 km, else to the local MWL solar math in `PrayerTimes` — so Qibla and
    the silence scheduler work fully offline. API times render in the API's own `meta.timezone`.
    Verified identical to the API on-device.
18. **The routine is data, not code.** `model/RoutineAction.kt` is the single catalogue (label,
    description, `ActionPhase`, `ActionGroup`, `ActionRequirement`, `defaultEnabled`). Adding an
    action is one enum entry plus one application site in `RoutineEngine`; the Settings action sheets,
    selected counts and access hints all derive from the catalogue. Unsupported actions are not listed.
    Fresh-install defaults are in `RoutineAction.DEFAULT_ENABLED`, never in `SettingsStore`.
19. **The routine snapshot is captured once, restored per-part, and completed later.** `RoutineEngine.apply`
    reuses an existing `routine_snapshot` so a repeated ENTER cannot overwrite the true pre-arrival
    values, and `revert` only puts back the parts the enabled on-exit actions cover — what is left
    stays in the snapshot (and Settings keeps offering *Restore now*). Fields are `UNSET = -1` when
    not captured, so `restoreVolume`/`restoreDndFilter` no-op instead of writing a value we never
    set. Every apply then calls `RoutineSnapshot.fillGaps`, which fills still-unset fields from a
    fresh capture: unset only ever means the action was armed while its access was missing, so the
    live value is still the original one. Without it, granting DND or WRITE_SETTINGS *after* the
    first arrival would leave those fields unset for good — the routine would silence/dim/lock on
    every later arrival and never put any of it back.
    The DND filter is captured whenever `SILENT_RINGER` (or a DND action) is armed, because silent
    itself can switch DND on; `restoreSound` puts the filter back **before** the ring mode. A
    restore the platform refuses (leaving silent while DND access is revoked, a missing
    WRITE_SETTINGS) is **not** dropped from the snapshot: only the parts that actually landed are
    cleared, so the next reconcile or *Restore now* retries them (§5.36).
20. **The ring mode is the last audio write and is verified against the persisted mode.**
    `STREAM_SYSTEM` **and `STREAM_NOTIFICATION`** are ringer-mode-affected streams on both the
    emulator (`dumpsys audio` → `0x1a6`) and the S25 (`0x126`), so writing either re-derives the
    ring mode from the volume policy a moment later — the real reason "Vibrate instead" appeared
    to beat "Silent ringer", because the default `MUTE_NOTIFICATION` was doing it. `applyOnArrival`
    therefore skips both writes while a ring-mode action is armed and writes that mode last; the
    Settings rows read "already handled by the ring mode". `setRingModeAndSettle` waits out the
    re-derivation, confirms again after an extra gap, and reads `Settings.Global.MODE_RINGER`
    instead of `AudioManager.getRingerMode()` (the latter can report the effective, DND-influenced
    mode — the emulator read SILENT while the stored mode was VIBRATE). Silent is always attempted
    first; a refusal falls back to vibrate (§5.36). Do not "fix" the skip or the persisted read
    without re-testing a full armed cycle on `MUTE_NOTIFICATION` + `MUTE_SYSTEM` + `SILENT_RINGER`.
21. **The satellite basemap needs a hand-built tile source.** `model/MapLayer.kt` is the catalogue
    (label, description, credit, `tileSource`); the stored value is the enum name (`map_layer`),
    decoded by `MapLayer.fromStorage`, which falls back to `STREETS` for anything unknown. Esri's
    service wants `{z}/{y}/{x}` — **row before column** — while every source osmdroid 6.1.20 ships
    (`XYTileSource` included) concatenates `{base}/{z}/{x}/{y}`, so the enum's private
    `OnlineTileSourceBase` subclass builds the URL itself from `MapTileIndex`. Max zoom is 19,
    which is where that imagery ends, and osmdroid clamps the map to the source's range. Both
    layers' licences require the credit to stay visible, so `MapCredit` draws it on the map as a
    tiny bottom-left label (faint light shadow for dark imagery, no background pill), never in
    Settings. The Home layers button directly toggles Streets/Satellite on each tap, including while
    picking, with no selection menu. Its accessible label names the next layer and its state describes
    the current layer. The choice still persists through `HomeViewModel.setMapLayer` / DataStore.
    Switching only swaps tiles (`setTileSource` in `rememberMosqueMapView`): pins, zone polygons and
    the picker are overlays, and each source caches under its own name.
22. **The you-are-here dot is added to the overlay list unconditionally and toggled with
    `isEnabled`.** The list is cleared and rebuilt by the `LaunchedEffect(mosques, picking)` effect,
    so a dot that was added/removed on fix changes would race that rebuild (get dropped, or be
    re-added behind it). It is instead added in the rebuild (halo under the zones, dot last so it
    draws over the pins) and the fix effect only moves it, hides it while `location == null`, and
    resizes the halo. Disabled overlays are skipped by osmdroid for both drawing *and* tap routing,
    which is why the dot also swallows its own taps (`setOnMarkerClickListener { _, _ -> true }`) —
    otherwise a tap on it would open an info bubble or, while picking, place a zone under the dot.
23. **"Inside" is the reported position inside the drawn circle — accuracy is not part of it.** One
    function decides it, `DetectionPipeline.isInsideZone(distance, radius)`, and the Home pill, the
    arrival check and the immediate check on save all route through it, so they cannot disagree (the
    map's polygon uses `zoneRadiusMeters(radius)`, which only supplies the 50 m fallback for a mosque
    with no radius). Consequences to keep in mind before "improving" it: a fix whose error circle
    overlaps the mosque circle while its centre is outside is **outside**; the comparison is inclusive
    at the boundary (`distance == radius` is inside); and because `GeofenceManager` registers the fence
    with the *same* radius, Play Services only wakes the app once the position itself crosses it. Any
    move to the generous `distance <= radius + accuracy` rule must therefore widen the registered
    fence by the same margin, or the app never hears about the positions it meant to accept. Tested by
    `ZoneBoundaryTest` (rule, boundary, touch case, pipeline/pill agreement) and end-to-end by
    `tools/zone-boundary-sweep.ps1`.
24. **A saved mosque is moved by dragging its pin, and the move runs its own verification pass.**
    Saved pins are `setDraggable(true)`, and osmdroid starts a marker drag from a **long press**
    (`Marker.onLongPress` — a fast swipe across a pin does nothing, which is also why the pin has to
    consume the press: that press otherwise belongs to the map, "drop a new pin here"). Two
    consequences, both found the hard way:
    - osmdroid's `moveToEventPosition` **snaps the marker's anchor onto the finger** when the drag
      starts, so a pin grabbed by its head jumped ~35 px and the coordinates that got saved were off
      by that much. `HomeScreen.keepGrabOffsetOnDrag` cancels it through `Marker.setDragOffset`
      (osmdroid converts that field as *millimetres*, hence the `25.4f / xdpi` conversion), fed by
      the DOWN position the map's own touch listener records.
    - A re-registered fence only ever raises an `ENTER` (`INITIAL_TRIGGER_ENTER`), so dropping a pin
      off a phone that was inside it produced no `EXIT` at all and left the routine armed.
      `HomeViewModel.moveMosque` therefore enqueues the matching `VerificationWorker` pass:
      `DetectionPipeline.moveTransition(distance, radius, hasOpenVisit)` returns ENTER when the phone
      is inside the moved circle, EXIT **only** when that mosque has an open visit
      (`AttendanceRepository.hasOpenVisit`), and null otherwise — without that guard, dragging an
      unrelated pin would close a visit that never opened and lift a routine that belongs to another
      mosque. All three branches are pinned in `ZoneBoundaryTest`.
    - The zone follows the finger live (`zonePolygons[id].points` re-pointed in `onMarkerDrag`) and
      the drag chip replaces the pill for the duration, so a mid-drag read-out can never contradict
      the badge above it. `draggedZone` is cleared on drop; the row is the source of truth from then
      on, and the map rebuilds from it.
25. **Arrival is level-triggered off the live fixes, and a trigger carries the fix it decided on.**
    Found on the S25 the hard way: the phone sat 20 cm *inside* a 60 m zone (`gps
    33.510389,-7.832038`, hAcc ≈ 11 m, centre 59.8 m away), so the map flickered red/grey while
    nothing ever muted. The fence is why. It reports a crossing the platform believes in, the worker
    then verified that report against `locationProvider.lastKnown()` — a *different* sample — and a
    rejection there is silent and final: Play Services has already moved to "inside", so no second
    `ENTER` arrives for that visit, and no attendance row is written either. Three parts to the fix:
    - `detection/ZoneWatch.kt` runs `DetectionPipeline.watchTransition(distance, radius,
      hasOpenVisit)` on every fix Home collects (same master switch as the background machinery), so
      the arrival follows the readings that paint the circle red. ENTER is the plain inclusive rule
      with no open visit; EXIT only once the fix is past `RELEASE_MARGIN_METERS` (25 m), so a phone
      on the rim cannot make the ringer flip. Enqueues are throttled per mosque by a 10 s cooldown.
    - `VerificationWorker` accepts an optional fix in its input. `HomeViewModel.moveMosque`,
      `MonitoringController.onMosqueAdded` and the watch all pass the reading they decided on, so the
      fix that decides an arrival is the fix that records it. Fence events carry none: they are
      verified against `lastKnown()` and, when that says "outside", against one fix requested freshly
      (`LocationProvider.current`, one-shot `getCurrentLocation`, 15 s cap — a single request, not a
      second location stream).
    - A software arrival re-registers the fences (`onMosquesChanged`) because the platform may still
      believe the phone is *outside*. Re-registration with `INITIAL_TRIGGER_ENTER` hands the matching
      `EXIT` back to the OS, which is what lifts the routine when the phone leaves; without it, a
      visit the watch opened had no exit path at all once the app stopped collecting fixes.
    `ZoneBoundaryTest` pins the watch's enter/hold/release branches (§6). Verified on `emulator-5554`
    with `adb emu geo fix`: 91 m inside a 100 m mosque → *Inside Zone*, row 18 opened,
    media/alarm/notification muted, arrival notice posted, both `VerificationWorker`s SUCCESS; at
    236 m out → row closed and every stream unmuted; the rim case (99 m inside a 100 m zone) → row 19
    opened + muted, exactly what used to be swallowed on the phone.
    Fixed alongside: `AttendanceRepository.recordEntry` guards its check-then-insert with a `Mutex` —
    two triggers landing together had produced two open rows with identical timestamps (rows 16/17 in
    the emulator's history).
26. **The you-are-here dot declines long presses, so a pin under it stays draggable.** osmdroid's
    `DefaultOverlayManager.onLongPress` walks the overlays *reversed* (top-most first) and stops at
    the first one whose `Overlay.onLongPress` returns true — and `Marker.onLongPress` returns its hit
    test **whether or not the marker is draggable** (bytecode checked in `osmdroid-android-6.1.20`).
    The dot is added last on purpose (drawn over the pins), so a pin dropped exactly on it — the
    natural way to test a zone without walking — could not be grabbed again: pressing the pin hit the
    dot, the dot reported a hit and dragged nothing. `HomeScreen.LocationDotMarker` overrides
    `onLongPress` to return false, which lets the press fall through to the pin underneath; the tap
    swallow (`setOnMarkerClickListener { _, _ -> true }`) is untouched. Verified on `emulator-5554`
    with a pin sitting on the dot (pin box `513,1146-564,1217`, dot `523,1162-555,1194`): pressing
    the pin's centre and dragging it away moved the mosque, closed visit 20 and unmuted every stream,
    where the same press had done nothing before the fix.
27. **The routine is reconciled against its owners, and presence decisions are serialized.** Reported
    on the S25: the circle turned red but the phone was not muted, and leaving the zone never put the
    sound back. Two root causes: (a) every ring-mode action was skipped without DND access, so a
    default routine left the ringer ringing; (b) every exit path was event-driven and lossy — the OS
    fence `EXIT` needs background location, and the watch only runs while Home collects fixes — and
    each event applied/reverted on its own view, so overlapping triggers (prayer window + visit,
    notify-only exit, repeated ENTER) could fight. The rewrite:
    - `routine/RoutinePlanner.kt` (pure, unit-tested) computes a `RoutinePlan(apply, restore,
      clearSuppression)` from **owners**: an open visit at a tracked `FULL_SILENT` mosque
      (`AttendanceDao.openRoutineVisitCount`, auto-silent on) and an open prayer window
      (`prayer_window_end` in DataStore, prayer silence + auto-silent on; sound subset only). No
      owner + pending snapshot → run the armed exit actions (+ `extraExit`, which the prayer end uses
      to force `RESTORE_SOUND`). An owner still present → re-apply only when an action is missing from
      `snapshot.actions`, DND/WRITE_SETTINGS was granted since the last apply (the snapshot now records
      `dnd_granted`/`write_settings_granted`), or a new visit opened; a part no owner wants any more is
      lifted (visit ended inside a prayer window → `RESTORE_DEVICE` only). `VIBRATE_PULSE` fires only
      for a new visit.
    - `routine/RoutineCoordinator.kt` is the single door (mutex). *Restore now* while an owner remains
      sets `routine_suppressed`; only a new full-silent visit or every owner leaving clears it.
    - `RoutineEngine.ringTarget(wanted, dndGranted, currentMode)`: silent wins and is always
      attempted; when the platform refuses it, `ringFallback` writes vibrate. Vibrate-only respects
      the one asymmetry — normal → vibrate is allowed without DND access, leaving silent is not.
      `MUTE_NOTIFICATION` and `MUTE_SYSTEM` are skipped, and their volumes not captured, whenever a
      ring-mode change will actually be made (the mode owns those streams, §5.20). The result is
      verified through `Settings.Global.MODE_RINGER`.
    - **Access grants are picked up on resume.** `MonitoringController.recheck()` (called from
      `MainActivity.onStart` and after any permission result) now reconciles the routine before its
      monitoring checks. The planner's `accessGained` branch was previously unreachable in
      practice: granting DND mid-visit never caused a pass, so the phone stayed on vibrate for the
      rest of the visit. It now upgrades vibrate → silent as soon as the app comes back.
    - **Restores are honest.** `RoutineEngine.revert`/`restoreNow` drop a snapshot field only when
      the write actually landed; a refused ring-mode/DND/device restore stays pending and is
      retried on the next reconcile (or by *Restore now*). A phone stuck in silent/DND therefore
      keeps the only record of how to get out instead of losing it.
    - **Notices follow the routine gate and the mute.** `PresenceEngine` posts the arrival notice
      *after* the routine has run (so the entry chime does not play over a phone being silenced)
      and only while `auto_silent` is on; the exit notice is gated the same way. A paused routine
      no longer posts either notice.
    - `detection/PresenceEngine.kt` (mutex) owns enter/exit. Enter skips untracked mosques; evidence
      is the carried fix if usable, else `lastKnown()` then `current()`. Fence `EXIT` is re-checked
      against a fresh `current()` fix (`PresenceRules.fenceExitConfirmed`: only a usable fix *inside*
      overrules; no fix → the exit stands). Exit with no open visit just reconciles.
    - `detection/PresenceRules.kt`: usable = accuracy ≤ 100 m and age in −30 s..2 min; release distance
      = radius + max(25 m, accuracy); departure dwell 20 s clearly outside, 1 min outside the drawn
      circle (§5.32). `ZoneWatch` (mutex) applies all three.
    - `VerificationWorker` is thin and unique per mosque (`"$TAG-$id"`, `APPEND_OR_REPLACE`) with a
      `source` input (`TriggerSource.FENCE/WATCH/MOVE/SAVE`).
    - `MonitoringController.disableMonitoring` closes every open visit (`closeAllOpen`) and lifts the
      routine; untrack/delete close that mosque's visit; alert-mode changes reconcile.
      `AttendanceRepository.recordExit` now shares `recordEntry`'s mutex.
    - Prayer workers: the silence worker stores the window end (input `window_end`) and reconciles;
      the restore worker clears it, reconciles with `RESTORE_SOUND`, and chains the next window with
      `allowImmediate = false`. `PrayerScheduler.cancel()` is now `suspend` and closes an open window.
    The background half of the watch is §5.28.
28. **The foreground service hosts the background watch (Phase 2).** Before this, the watch only ran
    on Home's 3 s stream, so with the app backgrounded exits depended on the OS fence alone (and that
    needs *Allow all the time*).
    - `DetectionForegroundService` collects its own fused stream and feeds `ZoneWatch.onFix`, which now
      returns the next `detection/WatchCadence.kt` pace (pure, `WatchCadenceTest`): open visit →
      INSIDE 20 s GPS; nearest tracked edge ≤ 300 m → NEAR 10 s GPS (also the starting pace);
      ≤ 2 km → APPROACH 60 s GPS; else / nothing tracked → FAR 180 s balanced power. A pace change
      restarts the request via `MutableStateFlow` + `collectLatest`. Unusable fixes still set the pace.
      `LocationProvider.locationUpdates(interval, highAccuracy)` picks the priority.
    - **Start guards.** `DetectionForegroundService.start(context, fromBackground): Boolean` needs a
      foreground location grant, and for `fromBackground` (boot, QS tile, refresh worker) also
      `ACCESS_BACKGROUND_LOCATION` on Q+ (`location/LocationPermissions.kt`): Android 14 throws on
      `startForeground(type=location)` from the background without it, and a `startForegroundService`
      start that never reaches `startForeground` crashes the app (the system posts the crash when
      the service stops). Android 12+'s `ForegroundServiceStartNotAllowedException` (an
      `IllegalStateException`) is caught at the call site. Inside the service `promote()` catches
      `SecurityException`/`IllegalStateException` as a last resort, then `stopSelf` +
      `START_NOT_STICKY`; a sticky restart after detection was turned off stops itself.
      `isRunning` (process-local, `@Volatile`) tells callers whether a start is needed.
    - `MonitoringController.ensureRunning(fromBackground)`: no-op when detection is off; otherwise
      schedules the refresh worker and starts the service if it is not running. Called from
      `MainActivity.onStart` (foreground — always allowed), `BootReceiver`, `GeofenceRefreshWorker`
      (which cancels itself when detection is off). The tile uses `enableMonitoring(fromBackground = true)`.
    - `GeofenceManager.register(mosques, near)` (mutex): checks FINE then background location, always
      `removeAll()` first, then adds `selectForRegistration(…, MAX_GEOFENCES = 100)` — nearest to
      `lastKnown()` past the cap (`GeofenceSelectionTest`). Returns `FenceResult(tracked, registered,
      FenceStatus)` (`ACTIVE`, `NO_MOSQUES`, `NO_LOCATION_PERMISSION`, `NO_BACKGROUND_PERMISSION`,
      `FAILED`), also published as `GeofenceManager.state: StateFlow<FenceState?>` and shown in
      Settings (§5.29).
    - `PresenceEngine.enter` returns false with detection off, so a watch fix or fence event already
      in flight when the switch flips cannot open a visit.
    - Home's and Qibla's 3 s high-accuracy streams follow the screen (`LifecycleStartEffect` →
      `startLocationUpdates` / `stopLocationUpdates`); the view models no longer start them in `init`.
29. **Permission and status UI says what is really happening (Phase 3).**
    - **Permissions split.** `ui/common/Permissions.kt`: `RequiredPermissions.missing(context)` returns
      independent `MissingPermission`s — `LOCATION` (no foreground grant), `PRECISE_LOCATION` (coarse
      only), `BACKGROUND_LOCATION`, `NOTIFICATIONS`. Before this, `POST_NOTIFICATIONS` was bundled with
      location, so a denied notification prompt kept "Location permission required" up forever and hid
      the background step.
    - **One launcher per screen.** `rememberPermissionStatus(onResult)` owns the
      `RequestMultiplePermissions` launcher, so a result is not lost when the banner that asked leaves
      composition; it re-reads the grants on every `ON_RESUME`. `PermissionBanners(status, shown)`
      draws one `AlertBanner` per missing grant, each with an "App settings" fallback (a permanently
      denied permission no longer shows a prompt).
    - **Background location on Android 11+** can only be granted on the app's settings page, so that
      banner deep-links there (`openAppDetailsSettings`, `ui/common/SystemSettings.kt`); on Android 10 it
      is still a runtime prompt.
    - **Grants made in system settings re-arm the fences and the routine.** `MonitoringController.recheck()`
      (called from `MainActivity.onStart` and after any permission result) first reconciles the
      routine — so a DND grant made mid-visit upgrades vibrate → silent and a previously refused
      restore is retried — then runs `ensureRunning` and re-registers the fences when the last
      `FenceStatus` was a permission refusal or `FAILED`.
    - **Settings** uses `ui/settings/DetectionSummary.kt` (pure, `DetectionSummaryTest`) in its
      read-only overview: off / nothing tracked / starting / watching N / nearest 100 of N / arming /
      not armed for lack of precise or "all the time" location / refused. The old switch is removed (§5.34).
    - **Home pill** (`ui/home/ZonePresence.kt`, pure, `ZonePresenceTest`) combines the circle test with
      the open visits (`AttendanceDao.observeOpenVisitMosqueIds`): *Inside Zone* only once the visit is
      open; *confirming…* inside the circle before that; *GPS too weak to confirm* when the fix fails
      `PresenceRules.isUsable`; *detection off* inside with the switch off; *Leaving zone · confirming…*
      outside with a visit still open (the exit dwell — 20 s clearly outside, a minute on the rim,
      §5.32). While that dwell runs, `ZonePill` also counts the remaining seconds down from
      `ZoneWatch.pendingExits` (§5.37). Red for the inside states.
    - **Home banners**, one at a time in this order: missing location grant → "Detection is off" (inside
      a zone with the switch off, "Turn on") → "Arrival routine is paused" (a visit is open but
      `auto_silent` is off, so the pill says *Inside Zone* while nothing was silenced; "Resume") →
      "Do Not Disturb access needed" (an armed on-arrival action needs DND and it is not granted) →
      notifications.
    - **Qibla.** Times are recomputed only when the fix moves ≥ 1 km or the date changes (the 30 s
      ticker rolls it at midnight); tomorrow's Fajr is computed too, so after Isha the countdown is
      `Fajr (tomorrow)` (`QiblaViewModel.nextPrayerAfter`, `NextPrayerTest`). Tomorrow always comes from
      the phone's MWL math (only today is fetched/cached), so it can differ from the Moroccan timetable
      by a few minutes until midnight. The footer now names both sources: Aladhan method 21 online,
      MWL offline.
    - Radius slider snaps with `roundToInt` (it truncated before, so a thumb at 59.99 m saved 59 m).
30. **Hardening (Phase 4).**
    - **No backup.** `android:allowBackup="false"`, `res/xml/data_extraction_rules.xml` (Android 12+:
      every domain excluded from `cloud-backup` and `device-transfer`; `allowBackup` alone does not
      stop device-to-device transfer there) and `res/xml/backup_rules.xml` (`fullBackupContent` for
      8–11, which lint's `DataExtractionRules` check asks for). The DB and DataStore hold a precise
      where/when log.
      Trade-off: a new phone starts empty; the CSV export is the way to keep history.
    - **CSV formula injection.** `util/Csv.kt` `cell()` prefixes `'` to a value starting with `=`,
      `+`, `-`, `@`, tab or CR (OWASP guidance), then RFC 4180-quotes on `,` `"` LF CR. `row()` runs
      every cell through it, including the duration and method columns. `CsvTest`.
    - **Notification ids.** Entry/exit notices used `System.currentTimeMillis().toInt()` (overflowing
      and collision-prone). Now `notify(tag = "visit-<mosqueId>", id = 1)`: one slot per mosque, so the
      exit notice replaces the entry notice. The tag keeps them clear of `FOREGROUND_ID = 1001`.
    - Manifest network comment and the README permission/deviation text now list every network use
      (OSM + Esri tiles, place search, Aladhan); "Tier 1" wording dropped (there is only one geofence
      step, no tiers).
    - `README.md` now opens with a **Features** section, a grouped list of every user-facing
      feature (detection, routine, map, adding mosques, history, Qibla/prayer, permissions,
      privacy). Its intro lists every network use, and its project layout covers the qibla/common UI,
      `ZonePresence`, `DetectionSummary`, `PrayerRepository`, `PrayerApi`, `Csv`, `CompassProvider`,
      `MapLayer` and the tile service. Keep that list current when a feature lands.
    - `tools/zone-boundary-sweep.ps1` `Get-PillState` reads *Leaving zone* as Outside: the script
      measures the circle, and just past the rim a visit may still be open (Phase 3 pill).
    - A fence `EXIT` re-checked by a fresh fix outside the circle closes at once (by design, §5.27);
      the watch's dwell (20 s clearly outside, a minute on the rim — §5.32) and the *Leaving* pill
      only last while the software watch alone is deciding.
31. **The zone editor fades while you size the circle, and zones are auto-numbered.**
    - `MosqueEditorSheet` (Home) has no name field any more. New mosques are saved as
      "Mosque N" via `nextMosqueName(existing)` (`ui/home/HomeScreen.kt`, pure,
      `MosqueAutoNameTest`): one past the highest saved auto-name, so a deleted number is never
      reused and custom names are ignored. `canSave` no longer waits on a typed name.
    - While the radius thumb is held (`Slider.onValueChange` → `onDraggingChange(true)`,
      `onValueChangeFinished` → false) the card container colour and its chrome animate to 5%
      alpha and the slider block to 50%, so the live circle on the map is what the user watches.
      Each part carries its own alpha: fading the whole card and dividing the slider's alpha out
      does not work, layer alpha is clamped to 1. Verified on the emulator with a mid-drag
      screenshot (2026-10-17).
    - Renaming lives in Settings: a pencil button per mosque row opens `RenameMosqueDialog`
      (`SettingsScreen.kt`), `SettingsViewModel.renameMosque` trims and ignores blanks. The name
      is display-only — geofences and visits key off the id — so nothing is re-registered.
    - The "not possible on Android" list (`BLOCKED_ACTIONS`) was removed the same pass: the
      routine editor offers only switches the app can actually flip.
32. **A departure has two clocks: 20 s clearly outside, one minute outside the drawn circle.**
    Reported on the S25: the map showed the phone outside its circle while the sound stayed muted and
    the pill read *Leaving zone · confirming…*. The release distance (radius + max(25 m, the fix's
    error), §5.27) was never reached, so a phone parked on the rim — or one under a coarse fix —
    could hold the visit open indefinitely with no fence `EXIT` to close it.
    - `PresenceRules.departureConfirmed(distance, radius, accuracy, outsideForMillis)` picks the wait
      from the reading: past the release distance → `EXIT_DWELL_MILLIS` (20 s); merely outside the
      circle → `OUTSIDE_CIRCLE_EXIT_MILLIS` (60 s). A fix inside the circle is never a departure
      however long the clock ran, so no caller can release a visit by passing a stale age.
      `dwellElapsed` is gone; `watchTransition` takes the new `outsideForMillis` (null = not outside),
      which keeps the distance rule and the time rule in one decision.
    - `ZoneWatch` keeps one clock per mosque (`outsideSince`), started by the first usable fix outside
      the **drawn** circle and cleared by any usable fix inside it, so it measures what the map paints
      rather than what the margin allows. It only advances on usable fixes: a minute without readings
      is not a minute outside. At the watch's own pace (INSIDE 20 s while a visit is open) the minute
      lands after ~3 fixes.
    - **The wait is visible (§5.37).** `ZoneWatch` publishes `pendingExits` while a visit is open and
      the phone is outside; the Home pill counts that deadline down and a silent notification mirrors
      it. The countdown and `departureConfirmed` share `PresenceRules.exitDwellMillis`, so the pill
      cannot show 0:00 before the engine would release.
    - Untouched: the fence-`EXIT` re-check and pin moves. The *Leaving zone · confirming…* pill still
      lasts at most a minute; it now counts that minute down (§5.37).
33. **History is a day/week dashboard with per-mosque drilldown.**
    - Gold Today and green This week totals, a seven-day activity chart, all-time total and day streak
      precede Today / This week / All time filters. Each mosque card shows its selected-period count;
      tapping opens its own day-grouped timeline. Mosque IDs keep identical names distinct.
    - `HistoryViewModel` combines the existing repository stream with a 30-second local calendar tick
      into one `HistoryState`, calculated on `Dispatchers.Default`. `computeVisitStats` is pure and
      groups by mosque ID, never by name. There are no extra database queries or schema changes.
    - Visits count once on their local entry date, including ongoing and overnight visits. Weeks start
      Monday; current-week totals exclude dates after today, while All time retains every row. Streaks
      run backwards from today or yesterday. Date/time-zone changes refresh a subscribed History screen.
    - Mosque detail sheets and the main timeline share date grouping and rows. Rows show arrival/exit
      times, duration or Ongoing, mosque ID and method; overnight exits include the exit date. Current
      mosque names come from the existing DAO join. Names wrap, sheet titles scroll, and UI formatters
      observe the Compose locale and the state's time zone. At large text sizes the chart becomes a
      readable daily list; light/dark colors use existing theme tokens.
    - Export still writes **all** visits through SAF, regardless of the active filter. UTF-8 CSV writing
      runs on IO, keeps formula-safe cells and reports success/failure. Cancel leaves history unchanged.
    - `HistoryStatsTest` adds 19 cases for local midnight, DST, Monday/year boundaries, duplicate names,
      future dates, ongoing/overnight visits, streaks, ordering and period/mosque count consistency.
    - Verified on the Android 37.2 emulator (2026-10-25): empty/populated states, 3 today / 12 this week /
      15 all time, same-name mosque isolation, ongoing rows, live rename, light/dark mode, 200% text at
      ~373 dp width and a long-name sheet in landscape. CSV from Today contained all 15 visits; cancel
      preserved the filter. Original emulator data and display settings were restored; no phone install.
34. **Settings is a compact routine and saved-mosque editor, not a setup/control panel.**
    - Removed Add Mosque Options (search/current-location handoff) and the Monitoring section (global
      detection and auto-silent switches). `SettingsViewModel` no longer has search dependencies or
      a monitoring setter, and `MainScreen` no longer passes an add-mosque navigation callback.
    - No service, worker, geofence, controller or persisted default was changed. Opening Settings never
      writes monitoring or routine preferences. Monitoring keeps its existing value; the Quick Settings
      tile remains its control. A previously false `auto_silent` can be resumed explicitly, never silently.
    - The surface-colored header and green overview match History. Read-only detection status remains
      visible even when the arrival routine is paused, so fence failures are never hidden by routine status.
      On arrival cards show selected counts for Sound & vibration, Do Not Disturb, Screen & device and
      Arrival notification; Restore & notify contains the exit actions. Cards open scrollable native
      sheets with full-row switch targets, automatic saves, access warnings and paused-state feedback.
    - Your mosques cards wrap full names, show ID/radius, retain individual tracking, and present explicit
      Full routine / Notify only choices with a selected checkmark. Rename has a labeled field; Delete
      requires confirmation and warns that attendance is also deleted. Permission grants, ringer warnings and Restore now remain
      accessible without expanding a category. Mosque creation remains on Home.
    - Uses existing theme tokens and icons, stable-key LazyColumns and saveable sheet/dialog selection;
      no new dependency or database migration. Rename/Delete use text-only buttons to fit large text;
      bottom-navigation labels use one-line ellipsis instead of breaking words (full accessible names remain).
      The existing PlaceSearch utility remains for connectivity checks in prayer-time retrieval, but no
      Settings search UI calls its Geocoder path.
    - Verified on Android 37.2 emulator (2026-10-25): empty/populated states, all five action sheets,
      saved toggles, DND/system-settings routes, explicit legacy routine resume, blank/long-name rename,
      individual tracking, both arrival choices, and delete cancel/confirm with visit-history removal.
      Monitoring stayed enabled with its foreground service running through Settings edits, app updates,
      navigation and app backgrounding. Three test fences were armed; opening Settings did not change
      the seeded paused routine. Light/dark, 200% text at ~373 dp and landscape sheets were exercised;
      Home/History/Qibla navigation remained reachable. No app runtime exceptions were logged.
      Original emulator database, preferences, tiles and display settings were restored; no phone install.
      Debug/release builds, all 131 unit tests and lint passed with zero Kotlin compiler warnings.
35. **Unified app design and mosque/silent-phone branding.**
    - `Theme.kt` explicitly defines light/dark primary, gold accents, surface-container, outline and error
      roles; sheets, navigation and dialogs no longer inherit unrelated Material purple defaults.
      `Color.kt` holds forest/mint/ivory/gold tokens, `Type.kt` provides the shared hierarchy, and Material
      shapes use a consistent 8–28 dp scale. Wallpaper colors remain disabled to preserve identity.
    - `ScreenScaffold` uses a neutral header with the compact vector brand mark; tab navigation keeps
      state and uses explicit semantic selected colors. Shared cards use 20 dp padding and alerts wrap
      their actions with matching error-container foregrounds. History filters retain selected checkmarks.
    - Qibla has a centered, scrollable layout, density-aware compass and upright system-scaled cardinal
      labels, accessible heading/bearing description, next-prayer card and explicitly labeled timetable.
      Prayer silence uses a full-row switch and wrapping, checkmarked time choices. Location lifecycle,
      prayer calculations, scheduling, countdown and tomorrow-Fajr behavior are unchanged.
    - Home uses wrapping status chips and bounded, scrollable panels with a separate tiny map credit.
      Wide landscape layouts place status at the left and editor/details at the right, leaving the centre
      pin exposed and avoiding a clipped status line at 200% text. The semantic gold + stays round;
      nameless saved-zone cards separate radius/distance from coordinates.
      The radius editor retains 20–100 m snapping, live preview and independent 5% card /
      50% slider opacity while dragging; map touch/drag/detection logic is unchanged.
    - Adaptive launcher/splash, monochrome notification/tile, and compact in-app logo resources depict a
      mosque inside a phone with a mute symbol. No new library, font download, database migration or
      background/detection preference change is involved.
    - Verified on Android 37.2 emulator (2026-10-25): all four tabs in light/dark, 200% text at ~373 dp,
      landscape controls, History filters/mosque sheet/CSV-picker cancellation, prayer buffers and saved
      routine switches. Home creation saved a numbered 90 m zone, slider hold/release retained 5%/50%
      transparency, and the landscape editor scrolled to Save with its centre pin exposed. Both map
      credits remained visible. Launcher, cold-launch splash, notification and Quick Settings marks were
      visually checked. Monitoring remained active through navigation and the paused routine stayed paused.
      No app runtime exceptions; original emulator database/preferences/tiles/display/animation settings
      restored after removing test monitoring. No physical-phone installation.
      Final debug/release builds, all 131 tests and lint passed with zero Kotlin compiler warnings.
36. **Silent mode beats vibrate — the platform bug chain fixed 2026-11-29.**
    Reported on the S25: with both *Silent ringer* and *Vibrate instead* armed, entering a mosque
    left the phone vibrating. Deep analysis found several independent causes; all are fixed.
    - **`STREAM_NOTIFICATION` is ringer-mode-affected.** The default `MUTE_NOTIFICATION` action
      zeroed a stream AudioService uses to re-derive the ring mode (`0x1a6` on the emulator,
      `0x126` on the S25), so the platform could flip a just-written SILENT back to VIBRATE. Only
      `MUTE_SYSTEM` was skipped. Both streams are now left to the ring mode whenever a ring-mode
      action is armed (§5.20), and neither volume is captured (the mode restores them).
    - **The read-back could lie.** `AudioManager.getRingerMode()` can report the effective mode —
      with DND on the emulator read SILENT while the stored mode was VIBRATE — so the old settle
      loop could declare success and stop. `setRingModeAndSettle` now waits, confirms again, and
      reads `Settings.Global.MODE_RINGER`; silent is always attempted first and only falls back to
      vibrate when the persisted mode refuses it.
    - **Silent toggles DND itself.** On AOSP the silent write turned DND on (`zen_mode 1`), but the
      snapshot only captured the interruption filter when a DND action was armed, so leaving the
      mosque restored the ringer and left DND on. The filter is now captured whenever `SILENT_RINGER`
      (or a DND action) is armed and restored **before** the ring mode.
    - **A failed restore lost its record.** `revert`/`restoreNow` cleared the snapshot fields even
      when the platform refused the write (leaving silent with DND access revoked, missing
      WRITE_SETTINGS), so the phone could stay stuck with no retry. Only landed parts are cleared;
      the rest stay pending and are retried by the next reconcile or *Restore now*.
    - **Mid-visit grants never reconciled.** The planner's `accessGained` branch existed, but no
      caller ran it when the user returned from the DND access screen. `MonitoringController.recheck`
      (app `onStart`, permission results) now reconciles before its monitoring checks.
    - **Entry notice played before the mute.** `PresenceEngine.enter` posted the arrival notice
      before calling the coordinator, so its chime/buzz played on a phone that was about to be
      silenced. The notice is posted after the routine; both notices are also gated by
      `auto_silent`, matching the "routine paused" state the UI shows.
    - **`VIBRATE_RINGER` no longer claims to need DND access** (normal ↔ vibrate is allowed without
      it); the DND banners now fire only for actions that really need the grant. *Silent ringer*'s
      description tells the user about the grant.
    - **Fence radius consistency.** `toGeofence` now uses `DetectionPipeline.zoneRadiusMeters`, so a
      legacy mosque with radius 0 gets the same 50 m circle the map draws instead of a zero-radius
      fence that can make Play Services reject the whole batch.
    - **Home explains a paused routine** with a banner (visit open + `auto_silent` off) and a
      one-tap *Resume*.
    Verified on `emulator-5554` (2026-11-29, final build): both ringer actions armed + DND access →
    60 m zone entry left `mode_ringer=0`, `zen_mode=1`, media/alarm muted; exit restored
    `mode_ringer=2`, `zen_mode=0`, media 5 / alarm 6 / notification 5, empty snapshot. DND revoked →
    entry attempted silent, failed, and settled on `mode_ringer=1` (vibrate) with DND untouched.
    New `RoutineSnapshotTest` (4) and updated planner ring tests; 137 unit tests total.
37. **A departure shows its countdown while it is being confirmed.**
    Requested: "when the phone is just leaving the zone … and the app is confirming, I need to see a
    countdown" — the confirmation window is real (unstable GPS vs. a real departure) but was only
    ever visible as static text.
    - **One clock, two consumers.** `PresenceRules.exitDwellMillis(distance, radius, accuracy)`
      returns null inside the circle, `EXIT_DWELL_MILLIS` (20 s) past the release distance, else
      `OUTSIDE_CIRCLE_EXIT_MILLIS` (60 s). `departureConfirmed` now delegates to it, and the UI reads
      it too, so the countdown cannot drift from the decision the watch makes.
    - **`ZoneWatch` publishes `pendingExits: StateFlow<Map<Long, PendingExit>>`.** A `PendingExit`
      carries mosque id/name, the first usable outside timestamp (`outsideSince`) and the applicable
      dwell; `deadlineMillis` is their sum. It is created only while the mosque has an open visit
      (nothing to confirm otherwise), survives an unusable fix (the map is seeded from the previous
      value and only usable readings rewrite or clear it), and is trimmed when the visit closes, the
      mosque is untracked/deleted, or the decision is enqueued.
    - **Home pill.** `HomeViewModel.exitCountdownMillis` combines that flow with a one-second ticker
      (`WhileSubscribed(5 s)`), taking the soonest deadline and clamping at zero. `ZonePill` collects
      it *inside the pill* — not in `HomeScreen` — so the tick does not recompose the map and every
      panel, and shows `Leaving zone · confirming… m:ss`
      (`DateUtils.formatElapsedTime`, rounded up). The pill's live region is suppressed while the
      number is ticking (TalkBack would otherwise announce it every second) and restored for the
      static states.
    - **Notification.** `Notifier.notifyExitPending` posts a low-priority notification on the
      detection channel, tag `exit-<mosqueId>` / id 2 (separate from the visit notices and the
      foreground service), titled "Leaving <mosque>" with a native chronometer counting down to the
      deadline (`setUsesChronometer` + `setChronometerCountDown`, API 24+). It is silent
      (`IMPORTANCE_LOW`, `setOnlyAlertOnce`), reposted only when the name or deadline changes, and
      `setTimeoutAfter(remaining + 2 min)` is a safety net if the process is killed mid-countdown.
    - **Dismissal is the single close path.** `PresenceEngine.closeVisit` (fence, watch, pin-move and
      forced exits) calls `ZoneWatch.dismiss(id)`; `endAllVisits` (detection off) calls
      `dismissAll()`. Both cancel the notification and stop the countdown before the visit is
      recorded closed. A fence `EXIT` confirmed by a fresh fix still closes immediately — there is
      no dwell to show in that path.
    - Not device-verified yet. Build bar: debug + release APK, `lintDebug` exit 0, **142** unit tests
      (five new in `PresenceRulesTest`: inside/null, short dwell, long dwell, accuracy-widened
      release distance, and countdown == `departureConfirmed` boundary).

---

## 6. BUILD, TEST & LINT

```powershell
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"

.\gradlew.bat :app:assembleDebug        # debug APK  → app/build/outputs/apk/debug/app-debug.apk
.\gradlew.bat :app:assembleRelease      # R8 + resource shrinking → app/build/outputs/apk/release/app-release.apk
.\gradlew.bat :app:testDebugUnitTest    # JUnit 4 + kotlinx-coroutines-test (142 tests)
.\gradlew.bat :app:lintDebug            # must exit 0
```

Unit tests worth knowing: `ZoneBoundaryTest` (the inside/outside rule — boundary, the
accuracy-touches-but-does-not-count case, that the pipeline agrees with the map's pill, and the
software watch's enter/hold/release branches; §5.23, §5.25, §5.32), `PresenceRulesTest` (usable fixes,
accuracy-aware release, fence-exit re-check, departure dwell, and the countdown agreeing with the
release decision; §5.37), `RoutinePlannerTest` (owners, suppression,
access gained, partial lift, one-shots, `ringTarget`/`ringFallback` precedence; §5.27),
`RoutineSnapshotTest` (fill-gaps merge and pending-restore contract; §5.19, §5.36),
`WatchCadenceTest` (background
watch pace bands; §5.28), `GeofenceSelectionTest` (nearest-100 fence cap; §5.28), `ZonePresenceTest`
(Home pill states), `DetectionSummaryTest` (Settings fence status), `NextPrayerTest` (tomorrow's Fajr
after Isha; all §5.29), `CsvTest` (quoting + formula defusing; §5.30), `MosqueAutoNameTest`
(auto-numbering of new zones; §5.31), `HistoryStatsTest` (local-calendar counts, streaks and
per-mosque filters; §5.33), `HaversineTest`, `GeoUtilsTest`, `PrayerQiblaTest`.

Boundary behaviour on a device (emulator only — mock coordinates cannot be injected into a physical
phone):

```powershell
.\tools\zone-boundary-sweep.ps1 -List                                    # saved mosques: coords + radius
.\tools\zone-boundary-sweep.ps1 -Mosque "Al-Noor"                        # point tests at radius ± step
.\tools\zone-boundary-sweep.ps1 -Mosque "Al-Noor" -WatchArrival          # + a real geofence arrival
```

It reads the app database through `run-as` (debug builds only), so the app must be installed and on
the Home tab. Measured on `emulator-5554` against a 100 m mosque: 90/95/99 m → *Inside*,
101/105/110 m → *Outside*, and a `GEOFENCE` attendance row appeared after stepping in from 250 m out.

`local.properties` (gitignored) must contain `sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk`.

`gradle/gradle-daemon-jvm.properties` (generated by Android Studio's *updateDaemonJvm*) pins the Gradle
daemon to **JDK 25** (`toolchainVersion=25`), matching Android Studio's bundled `jbr`. `gradle.properties`
also enables `org.gradle.tooling.parallel=true` for parallel IDE sync. Both came from Android Studio and
are committed so IDE and CLI builds behave identically.

Static APK verification (no device needed):

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\aapt2.exe" dump badging app\build\outputs\apk\debug\app-debug.apk
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\apksigner.bat" verify --print-certs app\build\outputs\apk\release\app-release.apk
```

---

## 7. SIGNING & VERSIONING

- Version source of truth: `versionCode` / `versionName` in `app/build.gradle.kts` (`0.1.0` / `1`).
- Release signing material now lives under **`.key_store/`**: `mosquetracker-release.jks` and
  `keystore.properties` (both gitignored). `app/build.gradle.kts` reads `.key_store/keystore.properties`
  first, then falls back to a root-level `keystore.properties` for backward compatibility. If no
  signing material is found (fresh clone/CI), release builds **fall back to debug signing** instead of
  failing, so `assembleRelease` always works. **Never commit or print keys/passwords.**
- `storeFile` in `keystore.properties` is resolved relative to that properties file's directory (so
  `storeFile=mosquetracker-release.jks` under `.key_store/` points to `.key_store/`), making it safe to
  relocate keys without changing passwords. `enableV1Signing = false`, `enableV2/V3/V4Signing = true`.
- Signing scheme: `enableV1Signing = false`, `enableV2/V3/V4Signing = true` (minSdk 26 makes JAR/v1
  signing unnecessary; v3 enables key rotation).
- Schema/version bump rule: bump `versionCode` every shipped build and `versionName` on user-visible
  changes.

---

## 8. DEVICE VERIFICATION (emulator RESOLVED via a local workaround; manual pass still TODO)

- **Status (2026-11-29, silent/vibrate + DND round trip):** `emulator-5554`, final build. With both
  *Silent ringer* and *Vibrate instead* armed and DND access granted, saving a mosque at the mock
  position (60 m zone, phone at its centre) opened a visit and set `mode_ringer=0`, `zen_mode=1`,
  media 0 / alarm 1; the app read mode 2 from `Settings.Global.MODE_RINGER` before the write and
  needed a second attempt before SILENT confirmed. Moving ~1.4 km out closed the visit and restored
  `mode_ringer=2`, `zen_mode=0`, media 5 / alarm 6 / notification 5, with `routine_snapshot` cleared.
  With DND access revoked, entry attempted silent, failed on all three reads, and fell back to
  `mode_ringer=1` (vibrate) with DND untouched. Granting DND mid-visit and bringing the app back to
  the foreground ran the `accessGained` pass (the snapshot's `dnd_granted` changed to true) — the
  reapply is now triggered; during that probe `AudioManager.getRingerMode()` reported SILENT while
  the stored mode was VIBRATE, which is why the engine reads `Settings.Global.MODE_RINGER`. Reset an
  emulator between runs with `adb shell cmd notification set_dnd off` and
  `adb shell cmd audio set-ringer-mode NORMAL`; those shell probes can otherwise leave DND/ringer
  out of step.
- **Status (2026-10-14):** the emulator now **boots and runs the app**. `emulator -list-avds` reports
  `Medium_Phone` and `Small_Phone`; a cold boot completed in ~38.7 s; `app-debug.apk` installed and
  `com.mosquetracker.app.debug/com.mosquetracker.app.MainActivity` became `topResumedActivity` with no
  crash. Evidence: `artifacts/emulator-dashboard.png` (gitignored).
- **Status (2026-10-17, real device):** Samsung **SM-S938B (Galaxy S25 Ultra), Android 17 / SDK 37**,
  debug build. The exit restore was observed working end to end there: entry muted media/alarm/
  notification/system, exit put media and alarm back to their captured values and cleared
  `routine_snapshot`. The emulator's `STREAM_SYSTEM` quirk does **not** reproduce on this build —
  `ringer mode affected streams = 0x126` (a different set from the emulator's `0x1a6`, but it still
  includes `STREAM_SYSTEM`), yet writing that stream lands on NORMAL rather than VIBRATE, and
  `set-ringer-mode SILENT` sticks — so the skip in §5.20 is harmless there and the ring mode is the
  real lever. **Follow-up (2026-11-29, §5.36):** `0x126` also includes `STREAM_NOTIFICATION`, and
  that stream — zeroed by the default `MUTE_NOTIFICATION` action — was the practical way a silent
  write was being re-derived to VIBRATE. Both streams are now skipped when a ring-mode action is
  armed, and the ring mode is verified through `Settings.Global.MODE_RINGER`. Access to check when a
  user reports "nothing happens": Do Not Disturb access (ring mode + DND actions) and "Modify system
  settings" (the display rows), plus the *Run the routine on arrival* master switch.
  `adb shell cmd notification allow_dnd <pkg>` grants the first for testing.
- **Status (2026-10-17, editable routine):** `RingerController` was replaced by `routine/RoutineEngine.kt`
  plus the `model/RoutineAction.kt` catalogue; the Settings "My Routine" card is now an editor with
  one switch per action. Verified on `emulator-5554` with `adb emu geo fix`:
  entry → ringer SILENT, media 0, notification 0, alarm at the device minimum, screen brightness
  24 (from 102); exit → ringer NORMAL, media 5, alarm 6, notification 1, brightness 102 — exactly
  the captured pre-arrival values, with `routine_snapshot` cleared from DataStore. Action toggles
  survive a force-stop + relaunch.
  **Quirk found and fixed:** on this build `STREAM_SYSTEM` and `STREAM_NOTIFICATION` are
  ringer-mode-affected streams (`dumpsys audio`: `ringer mode affected streams = 0x1a6`), so writing
  either zeroes the ring stream and lets AudioService re-derive the ring mode as VIBRATE a moment
  later — which silently undid "Silent ringer". `RoutineEngine` therefore skips both writes whenever
  a ring-mode action is armed (the ring mode already mutes those streams), re-asserts the ring mode
  last, and verifies it against `Settings.Global.MODE_RINGER` (§5.20, §5.36). The routine rows say
  "already handled by the ring mode" so the UI stays honest.
  Needs DND access for the ring-mode/DND actions, granted on the emulator via
  `adb shell cmd notification allow_dnd com.mosquetracker.app.debug`, and WRITE_SETTINGS for the
  display actions, granted via `adb shell appops set com.mosquetracker.app.debug WRITE_SETTINGS allow`
  (the system UI list omits the app, so grant it by shell when testing).
- **Status (2026-10-17, swallowed arrival on the rim):** the S25 reported "the circle becomes red but
  the sound is not muted". Diagnosis, with numbers: the phone's fix was
  `33.510389,-7.832038 hAcc ≈ 10.7 m` and the saved mosque sat at `33.51086,-7.83236` with a 60 m
  radius — **59.8 m away**, i.e. standing on the line, so the pill flickered while every fence `ENTER`
  was rejected against a different sample and never retried (root cause and fix: §5.25). Confirmed
  before the fix with the device DB empty of attendance rows despite the red circle, then fixed and
  verified on the emulator (§5.25). No DND/WRITE_SETTINGS probe is available for this build through
  `appops get` (`cmd appops` rejects `ACCESS_NOTIFICATION_POLICY` on SDK 37), so the phone's grants
  are read from the app's own Settings guard when it matters; `dumpsys location` shows the app's
  `HIGH_ACCURACY` request (`ProviderRequest[@+3s0ms … WorkSource{10548 com.mosquetracker.app.debug}]`)
  while Home is open.
- **Status (2026-10-16, mosque sound profile):** `RingerController` snapshotted ringer mode +
  media/alarm volumes on entry, zeroed them, and restored everything on exit (DataStore-persisted,
  voice-call stream never touched). Verified on `emulator-5554`: entry → ringer SILENT, exit →
  ringer NORMAL, snapshot holds the true originals.
  screenshots and pixel analysis — Home (Inside pill, gold + button, check-in card), Settings
  (tracking toggles flip detection both ways, search finds a place and opens the picker at it),
  editor sheet (radius slider + Save & Activate; zones auto-numbered), full save flow (DB row + instant
  check-in), and both Room migrations on real data (v1 → v2 → v3, rows preserved). No crashes.
  Test residue left on the emulator: an `Al-Noor` mosque + its open check-in (delete from
  Settings if unwanted).
- Still outstanding: the **manual checklist** (§9) — geofence enter/exit timing on real hardware,
  reboot and battery behaviour. On an emulator, `adb emu geo fix` can drive the geofence.

### Tools
- `tools/diagnose-emulator.ps1` — one-shot report (edition, Media Foundation, workaround copies) plus a
  real functional test (`emulator -list-avds`), then a verdict + fix.
- `tools/fix-emulator-mediafoundation.ps1` — applies/refreshes the workaround below (idempotent;
  `-Undo` removes it).
- `tools/verify-on-device.ps1` — build → install → launch → crash-watch logcat → screenshot → print the
  manual checklist. Works on a physical device **or** a running emulator.

### Symptom and root cause
- **Symptom:** Android Studio shows `Error running 'app': The emulator process for AVD Medium_Phone has
  terminated.` Gradle sync and `:app:assembleDebug` both succeed — only the emulator launch dies.
  `emulator.exe` exited `-1073741515` (`0xC0000135` = `STATUS_DLL_NOT_FOUND`) and `emulator -list-avds`
  printed nothing. Studio's `idea.log`: `Process finished with exit code -1073741515 (0xC0000135)`.
- **Root cause:** this machine is **Windows *N*** (`EditionID = ProfessionalN`), which ships **without
  Windows Media components**. `MFPlat.DLL` (Media Foundation Platform) is absent from `System32`, and
  **both `emulator.exe` and the qemu backend import it at load time** — so the loader aborts them before
  they run. (The `api-ms-win-crt-*.dll` entries a naive checker flags "missing" are a **false
  positive**: those are API-set contracts resolved by the loader, never real files on Win10+;
  `ucrtbase.dll` is present.)
- **Why the supported fix fails here:** the fix is the Media Feature Pack —
  ```powershell
  # Administrator PowerShell, then reboot
  Add-WindowsCapability -Online -Name Media.MediaFeaturePack~~~~0.0.1.0
  ```
  but on this machine it fails with **DISM error 14107 / `ERROR_SXS_TRANSACTION_CLOSURE_INCOMPLETE`
  (0x8007371b)**. `CBS.log` says `Plan: Populating already installed satellites for FOD:
  Media.MediaFeaturePack`: DISM believes the payload is present and never downloads it, while the
  closure is incomplete (`mfperfhelper`/`mfmediaengine` have **no** components in the store).
  `DISM /Cleanup-Image /RestoreHealth` ran for 12 min and did **not** fix it (RestoreHealth repairs
  corruption, not deliberately removed features). The supported route needs a matching
  **Features-on-Demand source** (the Windows 11 25H2 FoD ISO) via `Add-WindowsCapability -Source <ISO>`.

### The workaround that IS in place (local, reversible, no admin)
Media Foundation's DLLs are already *staged* in the component store, so they can be supplied locally.
`tools/fix-emulator-mediafoundation.ps1` copies the newest staged `mfplat.dll` into the three
directories the emulator loads from:
```
<emulator>\                       emulator.exe's own directory
<emulator>\lib64                  added to the backend's search path by the launcher
<emulator>\qemu\windows-x86_64    the qemu backend's own directory
```
- **Gotcha that cost the most time:** the launcher's verbose log prints `Adding library search path:`
  for `lib64`, `lib64\gles_swiftshader` and `lib64\vulkan` **only**. A copy in the emulator **root**
  fixes `emulator.exe` but the **child qemu never searches the root**, so `lib64` and the qemu dir are
  required too. The launcher **relays the child's exit code**, so qemu's `0xC0000135` masqueraded as
  the launcher's own failure.
- It touches **nothing** outside the emulator directory (no `System32`, no registry, no servicing).
  **Never** hand-copy `mfplat.dll` into `System32` — unsupported and breaks servicing.
- **Re-run the script after every Android Emulator SDK update**, which replaces those directories.
- Only `mfplat.dll` is needed; `mfcore.dll`/`mfperfhelper.dll` are not used at load time.
- Fallback: a **physical device** via `tools/verify-on-device.ps1` (the app needs no changes).

- This is a **machine/OS defect, unrelated to app code**. Do not "fix" it by changing app sources.
  Device-only behaviours stay marked `TODO(device testing)` (see `README.md`).

---

## 9. MANUAL CHECKLIST (run on real hardware)

1. Grant foreground location → "Allow all the time" → notifications → DND access from Home/Settings.
2. Save your current position as a mosque; confirm the pin, the green circle, the blue dot on your
   own position and the instant check-in.
3. Open Settings and confirm there are no Add Mosque Options or Monitoring sections; existing
   background detection must stay active. Open the action categories, change *Silent ringer*, *Mute media*
   and *Dim the screen*, and confirm choices persist after closing the sheet and relaunching. Check access
   hints, dark mode and large text. Walk/teleport across the zone boundary; confirm selected actions land
   on entry and exit actions put the originals back. Confirm Settings stops showing *Restore now*.
4. Confirm History shows the right Today/week totals and method. Switch Today / This week / All time;
   check per-mosque totals and open a mosque's visit sheet. Check ongoing/overnight rows, light/dark and
   large text. Export from Today and confirm the CSV still contains all history; cancel must change nothing.
5. Drag test (no walking): press and hold a saved pin and drag it onto your blue dot — the circle
   turns red, a visit row opens and the routine applies; drag it off again — green, visit closed,
   routine restored. Standing *on* the rim, expect the circle to flicker while the routine holds,
   and expect the visit to close once you have been outside the circle for a full minute (§5.25,
   §5.32). During that wait the Home pill and the lock-screen notification must count the remaining
   seconds down together, and both must clear the moment you step back inside (§5.37).
6. Untrack a mosque in Settings; confirm its fence stops firing and the Home pill ignores it. Test
   Full routine / Notify only, renaming (including blank/long names), and Delete cancel/confirm. Confirm
   deletion removes that mosque's visits only and other mosques continue tracking.
7. Switch the map style to *Satellite* (app bar layers button), confirm imagery loads and the
   corner credit changes, then confirm the choice survives an app restart.
8. Reboot the device; confirm monitoring restarts (boot receiver).
9. Battery: leave monitoring on for a few hours and check drain / OEM process killing.
10. Emulator, boundary: `.\tools\zone-boundary-sweep.ps1 -Mosque "<name>" -WatchArrival` must report
    *Inside* up to the drawn radius and *Outside* beyond it, and record exactly one arrival on entry
    (nothing while waiting outside).

---

## 10. DOCUMENTED DEVIATIONS FROM THE ORIGINAL SPEC

1. Haversine computed in Kotlin, not SQLite (§5.3).
2. Local `ImageVector` icon set instead of the frozen `material-icons-*` artifacts (§5.4).
3. `org.jetbrains.kotlin.android` intentionally not applied (AGP 9 built-in Kotlin) (§5.1).
4. The geofence step uses Play Services `GeofencingClient` because AOSP has no first-party geofence API (§5.6).
5. The editor sheet has no mini-map: the green circle drawn on the main map behind the sheet *is*
   the live radius preview (and the exact geofence that gets armed). That is also why the sheet
   fades to 5% (slider at 50%) while the radius thumb is held — the preview must stay visible.
6. Below API 33 the callback `Geocoder` API does not exist, so the retained `PlaceSearch` utility uses
   blocking `getFromLocationName` on `Dispatchers.IO` under `@Suppress("DEPRECATION")` there; API 33+
   uses the listener version. Its search path is no longer exposed by Settings (§5.34).
7. Prayer times are computed offline (MWL convention) and land within ~10 minutes of published
   timetables — fine for a ±15 min silence buffer, not authoritative. Where twilight never gets
   deep enough (high-latitude summer), Fajr/Isha fall back to the seventh-of-night rule.
8. `MUTE_SYSTEM` **and `MUTE_NOTIFICATION`** are skipped when a ring-mode action is armed (§5.20,
   §5.36) — the ring mode already mutes the streams it governs, and writing them separately lets
   the platform re-derive the ring mode (which is what made vibrate beat silent). Actions Android
   reserves for the system are not built at all: the editor offers only switches the app is allowed
   to flip, so nothing armed can silently fail to run.

Network sync of attendance is intentionally **out of scope** for the MVP; the schema and repositories
are local-only and a sync layer can be added later without changing the tables.
