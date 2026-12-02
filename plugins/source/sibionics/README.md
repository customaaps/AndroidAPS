# Sibionics (native) BG source

Direct BLE driver for Sibionics CGM transmitters inside AndroidAPS. AAPS itself connects to the
transmitter, runs the vendor protocol and inserts readings — no Si App or other third-party app in
between. Ported from the Sibionics driver in JugglucoNG (`tk.glucodata.drivers.sibionics`): the
protocol, firmware-exact algorithm cores and estimators are ported verbatim, only the app plumbing
(BLE transport, storage, UI) is AAPS-native.

## Sensor variant coverage

| Variant | Protocol / core | Verification status |
|---|---|---|
| Sibionics 2 (V120) | V120 protocol + auth, v116A core | Replay-verified. Physical session pending. |
| Sibionics GS1 EU | v116A core | Replay-verified. Physical session pending. |
| Hematonix | v116A core | Replay-verified. Physical session pending. |
| Sibionics GS1 CN | Chinese protocol, v115G core | Replay-verified. Physical session pending. |
| Sibionics GS3 | v116A-family core | **Replay-verified only — no hardware available, never physically tested.** |

Before trusting the driver for loop decisions on any variant, run at least one live session with
the same transmitter under JugglucoNG and compare readings. This has not been done yet for any
variant (see *Verification status* below).

## Pairing

Config Builder → BG Source → **Sibionics (native)** → enable, then on the plugin screen:

1. **Scan for transmitters** — lists advertising FF30 devices; tap one to fill in its address, or
   paste the BLE address by hand.
2. Or read the **sensor QR code** from the gallery (the QR payload can also be typed manually).
3. Pick the **sensor type** (must match the transmitter — the variant is locked afterwards).
4. **Pair and start** — the driver probes, authenticates, activates, time-syncs and starts
   streaming. Values appear in the AAPS graph and upload to Nightscout through the standard
   pipeline.

One sensor streams at a time. The registry keeps past sensor records (sensor replacement /
transmitter switch); pairing a new one makes it active and deactivates the previous one.

## Calibration

Leave the algorithm on **STOCK** and calibrate through the standard AAPS flow (BG graph →
calibration entry → Linear Calibration). The driver emits the vendor algorithm's own output and
adds nothing on top.

The JugglucoNG calibration machinery is fully ported and available as an advanced opt-in via the
**Sensor algorithm** preference (`*_CALIBRATED` modes, state model, balanced/responsive trackers,
Adaptive V2). Do not combine a `*_CALIBRATED` algorithm with AAPS Linear Calibration — both
corrections would stack.

## Advanced settings (plugin preferences)

- **Sensor algorithm** — estimation algorithm selection, STOCK by default (see above).
- **Sensitivity override** — per-sensor probe sensitivity override; wins over the QR-decoded value.
- **Auto reset (Sibionics 2)** — resets a Sibionics 2 transmitter near day 22, choosing a steady
  glucose window, with a reminder notification beforehand (reset now / postpone 2 hours). Off means
  only the safety reset before expiry. Other sensor types ignore this setting.

## Module layout

- `src/jvmSharedMain` — the ported pure-Kotlin corpus: protocol, session policy, exact cores
  (`SibionicsExactV116A`, `SibionicsExactV115GClip`/`Core`), algorithm pipeline and selections,
  `adaptive2/` estimators, sample journal, reset/startup policy, replay harness. Tested in
  `jvmTest` against the JugglucoNG replay CSVs.
- `src/androidMain` — the driver: `SibionicsBleManager` + `SibionicsGattClient` (service FF30,
  notify FF31, write FF32, battery 180F/2A19), registry over AAPS Preferences, `SibionicsPlugin`,
  setup activity and strings. Tested in `androidHostTest`.
- Readings go GATT notify → protocol parse → algorithm pipeline → journal append →
  `insertCgmSourceData` (`Sources.Sibionics`, `SourceSensor.SIBIONICS_NATIVE`). Algorithm
  checkpoints are saved after each batch and restored on reconnect or process restart; the rebuilder
  rebuilds state from the journal after gaps.

Notifications: sensor error, sensor expired, signal lost, reset reminder, duplicate source (an
Si-App broadcast source enabled alongside this one — both would insert the same readings).

## Verification status

- Replay suite: green — 35 `jvmTest` files (exact-core replay, protocol, algorithms, adaptive2,
  session/reset policy) plus 16 `androidHostTest` files (registry, plugin registration, BLE
  protocol dispatch, pairing, reset and battery flows).
- Physical verification: **pending for every variant.** Required before the branch is considered
  done: at least one live session per covered variant (Sibionics 2, GS1 CN, EU/Hematonix), with
  readings cross-checked against JugglucoNG on the same transmitter.
