# Sibionics Native BG Source for AndroidAPS — Design

Source material: the Sibionics CGM driver in **JugglucoNG**
(`Common/src/main/java/tk/glucodata/drivers/sibionics/`, ~61.5k lines Kotlin + ~5.6k lines tests with
replay CSV fixtures). Target: **AndroidAPS**, branch `4.0-sibionics-source`, cut from
`4.0-apex-integration` @ `0beedae7c8`.

## Sensor model (user decision)

**One streaming sensor at a time.** The registry may hold multiple paired sensor records (sensor
replacement / transmitter switch), but exactly one is active: it connects, streams and inserts
values. The setup wizard's "already paired" path offers activation of an existing record or pairing
of a new one; activating one record deactivates the previous one (disconnect + stop streaming,
records preserved). This matches the single-active-sensor pattern of all existing AAPS sources and
removes interleaving concerns from the connection manager.

## Verification scope (user decision)

Hardware available for physical verification: **Sibionics 2 (V120), GS1 Chinese, EU/Hematonix**
(v116A core). Coverage note: EU/Hematonix/Sibionics 2 all exercise the v116A core and Sibionics 2
exercises the V120 protocol+auth; GS1 Chinese exercises the v115G core and the Chinese protocol.
**GS3 is not covered** by available hardware: ship its support code as replay-verified only and
flag the variant as physically untested in the module docs. Per-variant acceptance for the covered
three: at least one live session cross-checked against JugglucoNG on the same transmitter.

## Intent and why

Run the Sibionics sensors (EU / Hematonix / Chinese GS1 / Sibionics 2 V120 / GS3 variants) directly
from AndroidAPS over BLE, with no third-party app in between, reusing the already-reverse-engineered
protocol, exact firmware-algorithm cores and alternative estimation algorithms from JugglucoNG.
The user runs AAPS as their loop app; today Sibionics values reach it only through external
broadcasts or the Si App. This makes AAPS itself the receiver.

## Decisions made (user + analysis)

1. **Pure Kotlin only.** No C++/native libraries, no JNI. The C++ layer in JugglucoNG
   (`Common/src/main/cpp/sibionics/`) backs only legacy native-sensor migration and is **dropped**.
   Every algorithm core is already pure Kotlin and ports as-is.
2. **Full algorithm scope.** All of it: the two exact vendor cores (`SibionicsExactV116A.kt`,
   `SibionicsExactV115GClip.kt`), `SibionicsAlgorithm` pipeline, all algorithm selections
   (STOCK, STOCK_CALIBRATED, STATE_MODEL, STATE_MODEL_CALIBRATED, BALANCED_TRACKER(±CAL),
   RESPONSIVE_ESTIMATOR(±CAL), ADAPTIVE_V2(±CAL)), and the `adaptive2/` package. Default selection
   in AAPS is STOCK (AAPS LinearCalibrationPlugin owns user calibration; see Calibration).
3. **New Gradle module**: `plugins/source/sibionics` (project path `:plugins:source:sibionics`,
   package `app.aaps.plugins.source.sibionics`), KMP module built on the `kmp-android-library`
   convention, mirroring `plugins/source` build conventions. `settings.gradle` gains one include;
   `appshell` picks the module up automatically. Default algorithm selection: STOCK (see
   Calibration below) — AAPS's LinearCalibrationPlugin is the primary user-calibration path.
4. **Source plugin** `SibionicsPlugin` in that module, modeled on `GlunovoPlugin`
   (`@ContributesIntoMap(AppScope, binding<PluginBase>())`, `@IntKey` in the free 400–550 BGSOURCE
   band, self-registering — no PluginsListModule edit on this branch). No WorkManager worker:
   readings are inserted directly from the GATT callback path, like Glunovo/Intelligo.
5. **Algorithm checkpoints and sensor registry live in AAPS `Preferences`** via module-local
   `StringPreferenceKey`/`LongPreferenceKey`/`BooleanPreferenceKey`/`IntPreferenceKey` enums
   (`registerKeyStrings("sibionics")` + one `StringOwnerModule("sibionics", ...)` line in
   `buildSrc/.../StringOwnerModules.kt`). Serialized blobs (algorithm snapshot, calibration
   baseline) ride in `StringPreferenceKey`s as base64, same encodings JugglucoNG already uses.
   AAPS export/import of preferences then carries the state for free.

## Goals

- Values identical to JugglucoNG output for the same transmitter: same protocol parse, same exact
  core, same algorithm selection semantics. Verified by porting the JugglucoNG test suite and
  replay CSVs (`sibionics_exact_v115g_replay.csv`, `sibionics_v116a_device_trace.csv`,
  `sibionics_v116a_real_events.csv`, `sibionics_exact_v116a_startup.csv`) into module `commonTest`
  and getting them green against the ported cores.
- End-to-end live reception: scan → connect (FF30) → probe/auth/activate/time-sync/data-request →
  stream → readings in AAPS graph, NS upload via the standard persistence pipeline.
- Setup flow inside AAPS: scan for transmitter, pair from QR (camera or manual entry), with the
  existing gating logic (`isSupportedQrPayload`, variant lock, probe sensitivity decode).

## Non-goals (this port)

- No Wear/wear push integration (no wear touchpoints exist for sources on this branch anyway).
- No migration from the legacy Si App / Juggluco native storage (`SibionicsLegacyMigration` dropped).
- No export-package journal integration (`SibionicsSourceJournalBackup` ported as a library piece,
  but AAPS export packages are not extended in this pass).
- No changes to existing SIBIONIC_* broadcast entries (`SIBIONIC_UNKNOWN`, `SIBIONIC_GS1`,
  `SIBIONIC_GS3` from the Si App stay untouched and semantic).

## Anti-goals (would make this a failure)

- Silent semantic drift in numeric code: algorithm cores, protocol and session-key derivation must
  be ported **verbatim** (only package/imports/log calls adapted). Any behavioral difference shows
  up in the replay suite.
- New inter-module dependencies beyond `core:*` and `implementation`/`ui` as needed by
  `plugins/source` conventions.
- Divergent registry semantics from JugglucoNG (sensor id format `SIBI:...`, variant ids,
  preference-key layout) without a documented mapping — AAPS-side keys may be renamed to AAPS style,
  but the stored semantics (what each field means) stay the same.

## Constraints

- Repo rules: AGENTS.md (this repo) — KMP layout, explicit imports, English-only strings,
  `stringResource()` in composables, no hardcoded theming, `clearFocusOnTap` on text-field screens,
  preference-key renames must change the key, tests for ported numeric code.
- Metro DI: no worker → no `SourceMetroGraph` edit; plugin self-registers via `@ContributesIntoMap`.
- Exhaustive `when` twins that must stay in lockstep: `SourceSensor` in
  `core/data/model/SourceSensor.kt` **and** `database/impl/entities/GlucoseValue.kt`, plus
  `database/persistence/converters/SourceSensorExtension.kt` (both directions) and
  `SourcesExtension.kt`, `UserEntry.Sources`/`core/data/ue/Sources.kt`,
  `UserEntryPresentationHelperImpl` (icon + color `when`s), `TranslatorImpl` (optional, has
  fallback), `prefs-schema.txt` snapshot (regenerated by `PreferenceKeySnapshotTest`).

## Architecture mapping (JugglucoNG → AAPS)

| JugglucoNG | AAPS replacement |
|---|---|
| `Natives.addGlucoseStreamBatchWithRawTemp` / `ensureSensorShell` / `setSensorManagedFamily` | `persistenceLayer.insertCgmSourceData(Sources.Sibionics, List<GV>(timestamp, value, raw, noise, sourceSensor = SIBIONICS_NATIVE), …)` (androidMain) |
| `HistorySyncAccess.storeCurrentReadingAsync` | same insert path (no separate live store) |
| `NightscoutUploadWake` | nothing — NS upload follows persistence automatically |
| `GlucoseUncertainty` | module-local port (kept verbatim) + mapped onto `GV.noise` where sensible; diagnostics keep the full estimate |
| `SuperGattCallback` base (connect/reconnect/dispatch/ownership) | self-contained GATT connection manager inside the module over raw `android.bluetooth` (service FF30 / notify FF31 / write FF32 / CCCD 2902; battery 180F/2A19), modeled on pump-driver transport style; the JugglucoNG phase machine (PROBE→AUTH→ACTIVATE→TIME-SYNC→DATA-REQ→STREAM, watchdogs, reconnect intervals, `SibionicsNotificationDispatcher`, `SibionicsAdvertisementRecovery`) is kept 1:1 |
| `SensorBluetooth` scan dispatch | module-owned BLE scan during setup + address-based reconnect afterwards (device address persisted per sensor record) |
| `SibionicsRegistry` (SharedPreferences `tk.glucodata_preferences`) | module registry over AAPS `Preferences` (key enums above); record layout, semantics, sensor-id format preserved |
| `UiRefreshBus` / `MainActivity` hooks | plugin state (`sensorBatteryLevel`, `hasSensorError()`), notifications via `NotificationId` additions (`SIBIONICS_*` IMPORTANT/CGM), standard AAPS refresh events |
| `SibionicsSetupWizard` (Compose, 1228 lines) | AAPS setup activity (pattern: `RequestDexcomPermissionActivity` + module manifest entry), launching from the plugin screen; reuses ported logic (`buildIdentity`, `isSupportedQrPayload`, FF30 scan, manual-entry dialogs adapted to AAPS Compose) |
| `Log` (tk.glucodata) | `AAPSLogger` (tag `SibionicsSource`) |
| `Natives`-backed `SibionicsLegacyMigration` | dropped (pure-Kotlin rule) |
| UI view modes / `ManagedSensor*` framework | only what `SibionicsPlugin` needs; the managed-sensor UI framework is not ported |

**Units (settled — verify verbatim during port):** the algorithm layer performs the single
mmol/L → mg/dL conversion (`displayMmol * SibionicsConstants.MGDL_PER_MMOLL`) before
`EmittedReading`; the journal keeps raw mmol/L. The AAPS glue receives mg/dL and inserts it into
`GV.value` with **no additional conversion anywhere**. The replay suite pins the cores' mmol
semantics; the mg/dL side is pinned by the constant and the single conversion point. No rounding
beyond what the ported pipeline already does.

**Calibration (user decision):** AAPS's `LinearCalibrationPlugin` is the **primary user-calibration
path** — it post-processes every source's values in `workflow/PrepareGraphDataRunner` via
`activeCalibration.calibrate(...)` (linear fit over CAL entries, with warm-up/delta/slope gates), so
a Sibionics source is covered by the standard AAPS calibration flow with zero extra code. Therefore:
the default algorithm selection is **STOCK** (not STOCK_CALIBRATED) — the driver emits the vendor
algorithm's own output and does not apply user calibration on top; the user calibrates through
standard AAPS (BG graph → calibration entry → CAL → linear fit). The ported JugglucoNG calibration
machinery (integrated baseline, calibration anchors, `*_CALIBRATED` selections,
`SibionicsAlgorithmRebuilder` anchor handling) is fully ported but available as an **advanced
opt-in** (algorithm-selection preference), documented as "Juggluco-identical mode" with a warning
not to stack it with AAPS linear calibration (double correction). No driver-side calibration UI in
P3; no AAPS `Calibration` records emitted by the driver itself.

**JugglucoNG calibration-mechanism mapping (settled):**

| JugglucoNG mechanism | Port decision |
|---|---|
| Probe sensitivity decode from QR AI(21) code (`SibionicsProbeSensitivity`, native-verified TSV) | Ported as-is in P1 (pairing-time, pure Kotlin) |
| User sensitivity override (wins over probe/active sensitivity) | Ported; advanced per-sensor preference in plugin settings, feeds `SibionicsAlgorithmContext.configure` |
| Integrated calibration anchors (display-series calibration + adaptive2 references) | Ported as-is; in AAPS the anchor source for `*_CALIBRATED` mode is **AAPS CAL records** — `persistenceLayer.getValidCalibrationEntriesSince(sessionStart)` converted to `SibionicsCalibrationAnchor`s. No separate anchor UI |
| App-level calibration screen (points, weighting modes, apply-to-past, freeze-history, import/export) | Not ported — generic JugglucoNG app UI, role covered by `LinearCalibrationPlugin` |
| In-sensor calibration | Does not exist for Sibionics (vendor rejects); N/A |

**Si App conflict guard (my call — veto if wrong):** in P2, when `SibionicsPlugin` streams while an
Si-App broadcast source (`PatchedSiAppPlugin`/`PatchedSinoAppPlugin`) is also enabled, emit an
IMPORTANT notification warning about duplicate CGM input; do not silently block either side.
Documented in the plugin description too.

**Test exclusion list (settled):** JugglucoNG tests for dropped subsystems are NOT ported:
`SibionicsLegacyMigrationTest`/`ExtraTests` (legacy migration), `SibionicsManagedSensorIdentityAdapterTests`
(managed-sensor framework), `SibionicsSourceJournalBackupTest` (kept only if trivially portable),
`SibionicsNotificationDispatcherTest` if it depends on Juggluco UI hooks, and the exact-core test
files that replay only through `Natives`. Everything testing protocol, cores, algorithms,
journal, session/reset policy, variant lock, probe sensitivity ports as-is.

**Data flow (AAPS):** GATT notify → `SibionicsNotificationDispatcher` → protocol parse →
`SibionicsAlgorithmContext` (exact core → optional calibration → selected estimator) →
`EmittedReading` → journal append (`SibionicsSampleJournal`, ported) → `insertCgmSourceData` →
graph/NS. Algorithm checkpoint saved after each batch, restored on reconnect/process restart;
`SibionicsAlgorithmRebuilder` rebuilds state from the journal after gaps or selection changes.

## KMP placement

- `commonMain`: constants, variants/keys, protocol, exact cores, adaptive2, balanced/responsive
  estimators, algorithm context, journal, session/reset/startup policy, replay harness, probe
  sensitivity, variant lock, notification dispatcher, source-journal backup, algorithm data types.
  All pure Kotlin/stdlib → testable in `commonTest` against the ported CSVs.
- `androidMain`: BLE manager + connection manager, advertisement recovery (Android BLE scan),
  registry (Preferences/Context), `SibionicsPlugin`, setup activity + wizard Compose, reset
  reminder, battery service reads, strings.xml.

## AAPS-wide touchpoint checklist (new source)

1. `SourceSensor.SIBIONICS_NATIVE` (text "SibionicsNative") in both enums + both converter `when`s.
2. `Sources.Sibionics` in `core/data/ue/Sources.kt` + `UserEntry.Sources` + `SourcesExtension.kt`.
3. `UserEntryPresentationHelperImpl`: icon (`IcPluginSibionics` or `IcGenericCgm`), color
   `ElementType.CGM_DEX.color()`.
4. `NotificationId`: `SIBIONICS_SENSOR_ERROR/EXPIRED/STABILIZING/SIGNAL_LOST` (CGM group).
5. `plugins/source/sibionics` strings: plugin name + `description_source_sibionics` (English only).
6. `settings.gradle` include; `StringOwnerModules.kt` entry; `prefs-schema.txt` snapshot update.
7. `SourceGraphTest` — only touched if a worker is added (we add none).

## Verification strategy

- **commonTest (must be green before any UI/BLE work merges):** ported JugglucoNG test suite
  (`drivers/sibionics/` 33 test files + `adaptive2/`), replay CSVs as test resources, exact-core
  replay equivalence. These tests are pure JVM — ported near-verbatim (package renames only).
- **androidHostTest:** registry round-trips over Robolectric Preferences, plugin registration
  (per `SourceGraphTest` style), setup gating logic, protocol dispatch.
- **Physical verification (required, cannot be CI):** real transmitter connect/auth/stream; dose-
  independent but still sensor-in-the-loop: readings must be cross-checked against JugglucoNG on
  the same transmitter for at least one session per variant before the branch is considered done.
  Never claim "working" from logs alone (repo rule).

## Phases

1. **P1 — portable core + tests:** module skeleton (build file, settings, StringOwnerModule), port
   the pure-Kotlin corpus, port the test suite + CSVs, get commonTest green. Commit as a self-
   contained, reviewable unit.
2. **P2 — BLE + plugin wiring:** connection manager (adapted `SibionicsBleManager`), registry on
   Preferences, `SibionicsPlugin`, persistence inserts, enum/converter/extension touchpoints,
   notifications, androidHostTests.
3. **P3 — setup UX:** setup activity (scan/QR/manual), algorithm-selection preference (STOCK
   default; `*_CALIBRATED` variants as advanced opt-in with stacking warning), sensitivity,
   battery display, reset policy/reminder wiring. No calibration UI — AAPS's own flow covers it.
4. **P4 — polish:** diagnostics traces, replay harness exposure, journal backup hooks, docs.

P1 alone produces no user-visible change; P2 must reach "connects and shows values" before P3.

## Risks

- **BLE manager rewrite is the highest-risk piece** (auth handshake with per-variant baked keys,
  RC4 session-key derivation, reconnect/watchdog timing). Mitigation: port the state machine and
  protocol bytes verbatim; only the Android plumbing (GATT connect API, scan) is rewritten; verify
  against a real transmitter early in P2, not after P3.
- **Metro/KMP conventions** (assisted-inject name matching, `@IntKey` collisions in 400–550) —
  verify `@IntKey` freedom for the chosen value during P2 planning.
- **Test porting volume** (~5.6k lines + 700 KB CSVs) — mechanical, but CSVs must stay byte-identical.
- License/attribution: code comes from the user's own JugglucoNG work; keep a short header comment
  on the ported core files noting their origin, without leaking personal data.

## Left to the builder (settled by a sensible builder unless flagged)

- Exact `@IntKey` value for `SibionicsPlugin` (must be free in 400–550).
- Exact preference-key names in AAPS style (semantics fixed above).
- Icon choice (`IcPluginSibionics` new vs `IcGenericCgm` reuse) and its preview file.
- Whether `TranslatorImpl` gets an explicit case or relies on the fallback.
- GV `noise` mapping details for `GlucoseUncertainty` (documented in module code).
