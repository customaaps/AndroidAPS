package app.aaps.plugins.source.sibionics

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import app.aaps.core.data.model.GlucoseUnit
import java.io.File

/**
 * Sibionics protocol driver.
 *
 * Ported from JugglucoNG's `SibionicsBleManager`: phases, auth key rotation, activation, time sync,
 * data requests, packet parsing and the exact-core algorithm pipeline are the same. The Android
 * GATT plumbing lives in [SibionicsGattClient]; Juggluco-specific storage (`Natives`, HistorySync,
 * UiRefreshBus, managed-sensor framework) is replaced by [Listener] callbacks. Values are emitted
 * in mg/dL already — the single mmol/L→mg/dL conversion stays inside the P1 algorithm layer.
 */
internal class SibionicsBleManager(
    private val record: SibionicsRegistry.SensorRecord,
    private val registry: SibionicsRegistry,
    private val transport: SibionicsGattClient,
    private val listener: Listener,
    private val filesDir: File,
    private val anchorSource: SibionicsCalibrationAnchorSource = SibionicsCalibrationAnchorSource.None,
    post: ((Runnable) -> Unit)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    interface Listener {
        fun onReadings(readings: List<EmittedReading>)
        fun onStatus(status: String)
        fun onBattery(percent: Int?)
        fun onError(message: String)
        fun onDisconnected()

        /** The sensor is inside the reset window; [nowMs] is when the policy fired. */
        fun onResetReminder(dueAtMs: Long, hardDeadlineMs: Long, nowMs: Long) = Unit

        /** The sensor passed its expected lifetime. */
        fun onSensorExpired() = Unit

        /** A reset command reached the transmitter. */
        fun onResetSent() = Unit
    }

    data class EmittedReading(
        val sampleMs: Long,
        val glucoseMgdl: Float,
        val rawMgdl: Float,
        val temperatureC: Float,
        val impedance: Float,
        val index: Int,
        val live: Boolean,
        val uncertainty: GlucoseUncertainty? = null,
    )

    private enum class Phase { IDLE, HANDSHAKE, AUTHENTICATING, ACTIVATING, REQUESTING_DATA, STREAMING }

    private val worker: HandlerThread? = if (post == null) HandlerThread("sibionics-ble").apply { start() } else null
    private val handler = Handler(worker?.looper ?: Looper.getMainLooper())
    private val dispatcher = SibionicsNotificationDispatcher(post ?: { handler.post(it); Unit }) { handlePacket(it) }
    private var algorithm = SibionicsAlgorithmContext(record.sensorId)
    private val journal = SibionicsSampleJournal(
        File(filesDir, "sibionics-managed/${SibionicsJournalPath.directoryFor(record.sensorId)}/source-samples-v1.bin"),
    )

    @Volatile
    private var phase = Phase.IDLE
    @Volatile
    private var protocolMode = record.variant.let { registry.loadProtocolMode(record.sensorId) }
        .let { SibionicsConstants.initialProtocolMode(record.variant, it) }
    @Volatile
    private var keyGroupIndex = 0
    @Volatile
    private var lastIndex = registry.loadLastIndex(record.sensorId)
    @Volatile
    private var startTimeMs = registry.loadStartTimeMs(record.sensorId)
    @Volatile
    private var lastSeenMs = 0L
    @Volatile
    private var stopped = false

    private var latestGlucoseMgdl = Float.NaN
    private var latestRateMgdlPerMin = Float.NaN
    private var latestReadingTimeMs = 0L

    private val autoResetDays = SibionicsResetPolicy.normalizedDays(
        record.variant,
        registry.loadAutoResetDays(record.sensorId),
        registry.hasAutoResetSetting(record.sensorId),
    )

    @Volatile
    private var autoResetNotBeforeMs = registry.loadAutoResetNotBeforeMs(record.sensorId)

    @Volatile
    private var pendingResetCommand = registry.isResetRequested(record.sensorId)

    @Volatile
    private var autoResetScheduled = false

    /** A reset was written; wait for the sensor to restart, or force a reconnect if it does not. */
    private var resetAwaitingDisconnect = false

    /** A restarted session's page was set aside; drop the rest of the old link until reconnect. */
    @Volatile
    private var restartDownloadPending = false

    /**
     * Samples recorded before the driver started are model and journal input, but they are never
     * emitted to AAPS: enabling the source mid-session must not backfill the graph with history.
     * A floor persisted by the previous run lowers the bound to the last reading already inserted,
     * so readings recorded while the app was dead are still emitted on restart.
     */
    private val emissionFloorMs: Long = registry.loadEmissionFloor(record.sensorId).takeIf { it > 0L } ?: clock()

    /** First index below the cursor the source journal is missing, or -1 when it is whole. */
    @Volatile
    private var journalBackfillFromIndex = -1
    @Volatile
    private var journalBackfillTurn = false
    private var connectionRequestedBackfillPage = false

    /** The exact state could not be restored; a complete journal is needed before rebuilding. */
    private var backfillRebuildPending = false

    private enum class BatteryReadPurpose { STABILIZATION, PERIODIC }

    private var batteryPurpose: BatteryReadPurpose? = null
    private var batteryRequestedAtMs = 0L
    private var batteryAttempts = 0
    private val batterySamples = ArrayList<Int>(SibionicsBattery.MAX_STABILIZATION_ATTEMPTS)
    private var batteryStabilizationComplete = false
    private var batteryLevelPercent: Int? = null
    private var batteryLevelAtMs = 0L

    private val gattListener = object : SibionicsGattClient.Listener {
        override fun onConnected() {
            restartDownloadPending = false
            connectionRequestedBackfillPage = false
            dispatcher.beginSession()
            listener.onStatus("Connected")
        }

        override fun onServicesReady() {
            if (pendingResetCommand) {
                pendingResetCommand = false
                if (!writeResetCommand("pending")) {
                    pendingResetCommand = true
                    listener.onStatus("reset-write-failed")
                }
                return
            }
            startProtocolProbe()
        }

        override fun onPacket(bytes: ByteArray) {
            dispatcher.dispatch(bytes)
        }

        override fun onWriteResult(ok: Boolean) {
            if (!ok) listener.onError("Sibionics write failed")
        }

        override fun onBattery(percent: Int?) {
            val purpose = batteryPurpose
            if (purpose == null) {
                percent?.let(::publishBattery)
                return
            }
            batteryPurpose = null
            finishBatteryRead(purpose, percent)
        }

        override fun onDisconnected(status: Int) {
            dispatcher.invalidateSession()
            cancelProtocolTimers()
            resetBatterySession()
            resetAwaitingDisconnect = false
            listener.onDisconnected()
            if (!stopped) handler.postDelayed({ if (!stopped) transport.connect(0) }, RECONNECT_DELAY_MS)
        }

        override fun onError(message: String) = listener.onError(message)
    }

    init {
        transport.listener = gattListener
        restoreState()
    }

    private fun restoreState() {
        val sensitivity = sensitivity()
        val selection = registry.loadAlgorithmSelection(record.sensorId)
        algorithm = SibionicsAlgorithmContext(record.sensorId).also {
            it.configure(
                shortCode = record.shortCode,
                sensitivity = sensitivity,
                variant = record.variant,
                selection = selection,
            )
        }
        if (lastIndex <= 0) return
        if (algorithm.restore(registry.loadAlgorithmState(record.sensorId))) {
            startJournalBackfillIfGap()
            return
        }
        rebuildFromJournal(selection, sensitivity)
    }

    /**
     * The exact state is intact, so a hole in the journal only affects future rebuilds. Repair it
     * in the background: every other connection fetches one missing page while the live stream
     * keeps running on the exact model.
     */
    private fun startJournalBackfillIfGap() {
        val gap = journalRepairStart() ?: return
        journalBackfillFromIndex = gap
        journalBackfillTurn = true
        listener.onStatus("journal-backfill-from-$gap")
    }

    /**
     * First missing page worth asking the sensor for. A journal that does not begin at the
     * sensor's first minute was started mid-session (the app was installed later, or the file
     * belongs to another session) - refilling it backwards would mix sessions, so only a hole
     * inside a journal that already spans the session start is repaired.
     */
    private fun journalRepairStart(): Int? {
        if (lastIndex <= 1) return null
        val snapshot = journal.snapshot()
        if (snapshot.none { it.index <= 1 }) return null
        if (snapshot.any { it.variantId != record.variant.ordinal }) return null
        return journal.firstMissingIndex(1, lastIndex)
    }

    private fun sensitivity(): Float =
        registry.loadAlgorithmSensitivityOverride(record.sensorId)
            ?: SibionicsSensitivity.sensitivityFor(record.shortCode, record.variant, registry.loadProbeCode(record.sensorId))

    /**
     * A snapshot that no longer matches the journal (selection change, corrupt or older checkpoint)
     * is rebuilt from the journalled source samples instead of silently restarting the model cold.
     * A journal that does not represent this cursor belongs to another session and is never mixed.
     */
    private fun rebuildFromJournal(selection: SibionicsAlgorithmSelection, sensitivity: Float) {
        val sources = SibionicsStartupRecovery.sourcesForCheckpoint(journal.snapshot(), lastIndex, record.variant)
        if (sources == null) {
            val gap = journalRepairStart()
            if (gap != null) {
                // The sensor still has the missing pages: fetch them page by page and rebuild
                // once the journal covers the cursor. Live samples keep flowing from a cold model.
                listener.onStatus("restore-failed-backfill-$gap")
                journalBackfillFromIndex = gap
                journalBackfillTurn = true
                backfillRebuildPending = true
                val cursor = lastIndex
                algorithm.reset()
                registry.clearAlgorithmState(record.sensorId)
                registry.saveLastIndex(record.sensorId, cursor)
                return
            }
            listener.onStatus("restore-failed-reset")
            algorithm.reset()
            lastIndex = 0
            registry.clearAlgorithmState(record.sensorId)
            return
        }
        listener.onStatus("restore-failed-rebuilding-${sources.size}")
        val anchors = if (selection.calibrationEnabled) anchorSource.anchors(startTimeMs) else emptyList()
        val calibration = SibionicsAlgorithmContext(record.sensorId).also {
            it.configure(record.shortCode, sensitivity, record.variant, selection)
        }
        val rebuilt = SibionicsAlgorithmRebuilder.rebuild(
            sensorId = record.sensorId,
            sourceSamples = sources,
            selection = selection,
            variant = record.variant,
            shortCode = record.shortCode,
            sensitivity = sensitivity,
            unitIsMmol = false,
            referenceAnchors = anchors,
            calibrateDisplaySeries = { display, timestamps ->
                if (!selection.calibrationEnabled) {
                    display
                } else {
                    FloatArray(display.size) { index ->
                        calibration.applyIntegratedCalibration(
                            stockMmol = display[index] / SibionicsConstants.MGDL_PER_MMOLL,
                            eventTimeMs = timestamps[index],
                            anchors = anchors,
                        ) * SibionicsConstants.MGDL_PER_MMOLL
                    }
                }
            },
        )
        algorithm = rebuilt.context
        journalBackfillFromIndex = -1
        journalBackfillTurn = false
        backfillRebuildPending = false
        registry.saveAlgorithmCheckpoint(record.sensorId, lastIndex, algorithm.snapshot())
        rebuilt.calibrationBaseline?.let { baseline ->
            registry.saveIntegratedCalibrationBaseline(
                record.sensorId,
                SibionicsRegistry.IntegratedCalibrationBaseline(
                    unit = GlucoseUnit.MGDL.ordinal,
                    values = baseline.values,
                    timestamps = baseline.timestamps,
                ),
            )
        }
        listener.onStatus("rebuilt-${rebuilt.readings.size}")
    }

    fun start() {
        stopped = false
        transport.connect(0)
    }

    fun stop() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        resetBatterySession()
        transport.close()
        phase = Phase.IDLE
        worker?.quitSafely()
    }

    private fun write(bytes: ByteArray, what: String) {
        if (!transport.write(bytes)) listener.onError("Sibionics $what write rejected")
    }

    /**
     * Reads the SIG battery level on the sensor's own one-minute cadence: three stabilization
     * samples inside a two-percent band, then a periodic refresh. A GATT connection carries one
     * operation at a time, so a pending read is abandoned after [BATTERY_READ_TIMEOUT_MS] instead
     * of queuing another one behind the notification stream.
     */
    private fun refreshBatteryIfDue(nowMs: Long = clock()) {
        if (stopped || lastSeenMs <= 0L) return
        val pending = batteryPurpose
        if (pending != null) {
            if (nowMs - batteryRequestedAtMs < BATTERY_READ_TIMEOUT_MS) return
            batteryPurpose = null
            finishBatteryRead(pending, null)
        }
        when {
            !batteryStabilizationComplete -> requestBatteryRead(BatteryReadPurpose.STABILIZATION, nowMs)
            batteryLevelPercent != null && nowMs - batteryLevelAtMs >= BATTERY_PERIODIC_INTERVAL_MS ->
                requestBatteryRead(BatteryReadPurpose.PERIODIC, nowMs)
        }
    }

    private fun requestBatteryRead(purpose: BatteryReadPurpose, nowMs: Long) {
        batteryPurpose = purpose
        batteryRequestedAtMs = nowMs
        if (!transport.readBattery()) {
            batteryPurpose = null
            finishBatteryRead(purpose, null)
        }
    }

    private fun finishBatteryRead(purpose: BatteryReadPurpose, percent: Int?) {
        if (purpose == BatteryReadPurpose.STABILIZATION) {
            batteryAttempts++
            if (percent != null) batterySamples += percent
            when (SibionicsBattery.stabilizationDecision(batteryAttempts, batterySamples)) {
                SibionicsBattery.StabilizationDecision.CONTINUE -> Unit
                SibionicsBattery.StabilizationDecision.STABLE,
                SibionicsBattery.StabilizationDecision.EXHAUSTED,
                -> batteryStabilizationComplete = true
            }
        }
        percent?.let(::publishBattery)
    }

    private fun publishBattery(percent: Int) {
        batteryLevelPercent = percent
        batteryLevelAtMs = clock()
        listener.onBattery(percent)
    }

    private fun resetBatterySession() {
        batteryPurpose = null
        batteryRequestedAtMs = 0L
        batteryAttempts = 0
        batterySamples.clear()
        batteryStabilizationComplete = false
    }

    /**
     * Runs the ported Sibionics 2 reset policy on the sensor's own cadence: a reminder inside the
     * four-hour lead window, an early reset once glucose is steady enough to be safe, and a forced
     * reset just before the transmitter would expire.
     */
    private fun runResetMaintenance(nowMs: Long) {
        if (record.variant != SibionicsConstants.Variant.SIBIONICS2 || startTimeMs <= 0L) return
        if (autoResetScheduled || pendingResetCommand) return
        if (nowMs < autoResetNotBeforeMs) return
        val decision = SibionicsResetPolicy.evaluate(
            nowMs = nowMs,
            startTimeMs = startTimeMs,
            autoResetDays = autoResetDays,
            postponedUntilMs = registry.loadResetPostponedUntilMs(record.sensorId),
            lastReminderAtMs = registry.loadResetReminderAtMs(record.sensorId),
            glucoseMgdl = latestGlucoseMgdl,
            rateMgdlPerMin = latestRateMgdlPerMin,
        )
        val hardDeadline = SibionicsResetPolicy.hardDeadlineMs(startTimeMs)
        if (nowMs >= hardDeadline) listener.onSensorExpired()
        if (decision.showReminder) {
            registry.markResetReminderShown(record.sensorId, nowMs)
            listener.onResetReminder(
                dueAtMs = SibionicsResetPolicy.dueAtMs(startTimeMs, autoResetDays),
                hardDeadlineMs = hardDeadline,
                nowMs = nowMs,
            )
        }
        if (!decision.resetNow) return
        autoResetScheduled = true
        listener.onStatus("auto-reset-due-${decision.forced}")
        requestReset()
    }

    /**
     * Sends the maintenance reset, or queues it when the link cannot carry a write yet. The queued
     * command goes out as soon as the next connection has its notifications enabled.
     */
    fun requestReset(): Boolean {
        registry.requestReset(record.sensorId)
        pendingResetCommand = false
        if (writeResetCommand("user")) return true
        pendingResetCommand = true
        listener.onStatus("reset-queued")
        if (!transport.isConnected) transport.connect(0)
        return true
    }

    private fun writeResetCommand(reason: String): Boolean {
        val ok = transport.write(SibionicsProtocol.buildMaintenanceResetPacket(record.variant))
        if (ok) markResetSent() else listener.onError("Sibionics reset-$reason write rejected")
        return ok
    }

    /**
     * The write reached the GATT stack, not the sensor restarting: the tracked session is kept
     * until the next link proves the new one, so no old page is re-published as fresh data.
     */
    private fun markResetSent() {
        autoResetScheduled = false
        pendingResetCommand = false
        resetAwaitingDisconnect = true
        handler.removeCallbacks(resetReconnectRunnable)
        handler.postDelayed(resetReconnectRunnable, RESET_RECONNECT_DELAY_MS)
        autoResetNotBeforeMs = clock() + AUTO_RESET_BACKOFF_MS
        registry.clearResetMaintenanceState(record.sensorId)
        registry.saveAutoResetNotBeforeMs(record.sensorId, autoResetNotBeforeMs)
        listener.onResetSent()
        listener.onStatus("reset-sent")
    }

    /** A transmitter that ignored the reset would otherwise leave the link half-open forever. */
    private val resetReconnectRunnable = Runnable {
        if (!resetAwaitingDisconnect || stopped) return@Runnable
        resetAwaitingDisconnect = false
        transport.close()
        transport.connect(0)
    }

    private fun scheduleHandshakeTimeout() {
        handler.removeCallbacks(handshakeTimeoutRunnable)
        handler.postDelayed(handshakeTimeoutRunnable, HANDSHAKE_TIMEOUT_MS)
    }

    private fun scheduleChineseProbeTimeout() {
        handler.removeCallbacks(chineseProbeTimeoutRunnable)
        handler.postDelayed(chineseProbeTimeoutRunnable, CHINESE_PROBE_TIMEOUT_MS)
    }

    private fun scheduleChineseDataTimeout() {
        handler.removeCallbacks(chineseDataTimeoutRunnable)
        handler.postDelayed(chineseDataTimeoutRunnable, CHINESE_DATA_TIMEOUT_MS)
    }

    private fun scheduleChinesePoll(delayMs: Long = CHINESE_POLL_INTERVAL_MS) {
        handler.removeCallbacks(chinesePollRunnable)
        handler.postDelayed(chinesePollRunnable, delayMs)
    }

    private fun scheduleStreamingTimeout() {
        handler.removeCallbacks(streamingTimeoutRunnable)
        handler.postDelayed(streamingTimeoutRunnable, STREAMING_TIMEOUT_MS)
    }

    private fun cancelProtocolTimers() {
        handler.removeCallbacks(handshakeTimeoutRunnable)
        handler.removeCallbacks(chineseProbeTimeoutRunnable)
        handler.removeCallbacks(chineseDataTimeoutRunnable)
        handler.removeCallbacks(chinesePollRunnable)
        handler.removeCallbacks(streamingTimeoutRunnable)
    }

    private val handshakeTimeoutRunnable = Runnable {
        if (phase == Phase.AUTHENTICATING || phase == Phase.ACTIVATING || phase == Phase.REQUESTING_DATA) {
            listener.onStatus("Handshake timeout")
            sendAuthPacket()
        }
    }

    private val chineseProbeTimeoutRunnable = Runnable {
        if (phase == Phase.HANDSHAKE) switchToV120("Chinese probe timeout")
    }

    private val chineseDataTimeoutRunnable = Runnable {
        if (!stopped && protocolMode == SibionicsConstants.ProtocolMode.CHINESE) {
            sendChineseDataRequest(probing = false)
            scheduleChineseDataTimeout()
        }
    }

    private val chinesePollRunnable = Runnable {
        if (!stopped && protocolMode == SibionicsConstants.ProtocolMode.CHINESE) {
            if (batteryPurpose != null) {
                scheduleChinesePoll(delayMs = 1_000L)
            } else {
                sendChineseDataRequest(probing = false)
                scheduleChinesePoll()
            }
        }
    }

    private val streamingTimeoutRunnable = Runnable {
        if (!stopped && phase == Phase.STREAMING && clock() - latestReadingTimeMs > CURRENT_FRESH_MS) {
            listener.onStatus("Streaming timeout")
            reconnect(RECONNECT_DELAY_MS)
        }
    }

    private fun startProtocolProbe() {
        when (protocolMode) {
            SibionicsConstants.ProtocolMode.V120 -> {
                phase = Phase.AUTHENTICATING
                listener.onStatus("Authenticating")
                sendAuthPacket()
                scheduleHandshakeTimeout()
            }

            SibionicsConstants.ProtocolMode.CHINESE -> sendChineseDataRequest(probing = false)
            SibionicsConstants.ProtocolMode.UNKNOWN -> sendChineseDataRequest(probing = true)
        }
    }

    private fun sendAuthPacket() {
        val order = SibionicsVariantLock.keyOrder(record.variant)
        val variant = order[keyGroupIndex.coerceIn(0, order.lastIndex)]
        val key = SibionicsProtocol.deriveSessionKey(variant)
        if (key == null) {
            if (++keyGroupIndex < order.size) sendAuthPacket()
            else listener.onError("No usable Sibionics key")
            return
        }
        write(SibionicsProtocol.buildAuthPacket(macBytes(), key), "auth")
    }

    private fun macBytes(): ByteArray? = SibionicsConstants.macBytes(record.address)

    private fun handlePacket(bytes: ByteArray) {
        if (stopped) return
        // Frame-level trace: the 2026-11-22 hardware log had no packet visibility, which turned
        // a diagnosable sensor behaviour into a guessing session.
        SibionicsLog.d(SibionicsLog.TAG, "rx ${SibionicsProtocol.toHex(bytes)} mode=$protocolMode phase=$phase")
        // AA55 frames belong to the Chinese parser no matter which protocol mode the session
        // recorded: the frame magic says which protocol the firmware speaks, not the type chosen
        // at setup. Routing by mode instead is what looped a V120-recorded session into the
        // handshake storm on hardware (2026-11-22 log).
        if (bytes.size >= 2 && bytes[0] == 0xAA.toByte() && bytes[1] == 0x55.toByte()) {
            handleChinesePacket(SibionicsProtocol.parseChinese(bytes))
            return
        }
        if (SibionicsProtocol.parseV120(bytes) is SibionicsProtocol.ParseResult.V120AuthRequired) {
            switchToV120("auth marker")
            return
        }
        handleV120Packet(SibionicsProtocol.parseV120(bytes))
    }

    private fun confirmProtocolMode(mode: SibionicsConstants.ProtocolMode) {
        if (protocolMode == mode) return
        protocolMode = mode
        registry.saveProtocolMode(record.sensorId, mode)
    }

    private fun switchToV120(reason: String) {
        handler.removeCallbacks(chineseProbeTimeoutRunnable)
        handler.removeCallbacks(chineseDataTimeoutRunnable)
        confirmProtocolMode(SibionicsConstants.ProtocolMode.V120)
        listener.onStatus("Switching to V120 ($reason)")
        sendAuthPacket()
        scheduleHandshakeTimeout()
    }

    private fun handleV120Packet(parsed: SibionicsProtocol.ParseResult) {
        when (parsed) {
            is SibionicsProtocol.ParseResult.Handshake -> handleV120Handshake(parsed.response)
            is SibionicsProtocol.ParseResult.V120Data -> {
                confirmProtocolMode(SibionicsConstants.ProtocolMode.V120)
                phase = Phase.STREAMING
                val now = clock()
                emitEntries(parsed.entries.map {
                    val current = it.eventTimeMs in
                        (now - CURRENT_FRESH_MS)..(now + MAX_FUTURE_DRIFT_MS)
                    Sample(it.index, it.eventTimeMs, it.rawMmol, it.temperatureC, it.rawImpedance.toFloat(), current)
                })
            }

            is SibionicsProtocol.ParseResult.V120AuthRequired -> switchToV120("v120 parser")
            is SibionicsProtocol.ParseResult.ChecksumError -> listener.onStatus("Checksum error")
            else -> Unit
        }
    }

    private fun handleChinesePacket(parsed: SibionicsProtocol.ParseResult) {
        when (parsed) {
            SibionicsProtocol.ParseResult.ChineseEcho -> {
                confirmProtocolMode(SibionicsConstants.ProtocolMode.CHINESE)
                handler.removeCallbacks(chineseProbeTimeoutRunnable)
                handler.removeCallbacks(chineseDataTimeoutRunnable)
                // The echo only acknowledges a request; the page comes unsolicited afterwards.
                if (phase != Phase.STREAMING) {
                    phase = Phase.REQUESTING_DATA
                    listener.onStatus("Requesting data")
                    scheduleChineseDataTimeout()
                }
            }

            is SibionicsProtocol.ParseResult.ChineseData -> {
                confirmProtocolMode(SibionicsConstants.ProtocolMode.CHINESE)
                handler.removeCallbacks(chineseProbeTimeoutRunnable)
                handler.removeCallbacks(chineseDataTimeoutRunnable)
                phase = Phase.STREAMING
                listener.onStatus("Streaming")
                emitEntries(parsed.entries.map {
                    Sample(it.index, it.eventTimeMs(nowMs = clock()), it.rawMmol, it.temperatureC, it.rawImpedance.toFloat(), it.isLive)
                })
                scheduleChinesePoll()
                scheduleStreamingTimeout()
            }

            SibionicsProtocol.ParseResult.V120AuthRequired -> switchToV120("chinese parser requested V120")
            is SibionicsProtocol.ParseResult.ChecksumError -> listener.onStatus("Checksum error")
            else -> Unit
        }
    }

    /**
     * The V120 handshake answers once per state transition. A sensor that repeats DATA_REQUESTED
     * is saying the previous request never landed; answering every repetition with a fresh
     * request turns one lost write into an unbounded ~60 ms loop that jams the write queue
     * (hardware log 2026-11-22: 51 requests in 3.7 s). Only the transition writes; repeats are
     * logged and handed to the handshake timeout.
     */
    private fun handleV120Handshake(response: SibionicsProtocol.ResponseType) {
        when (response) {
            SibionicsProtocol.ResponseType.AUTH_ACCEPTED -> {
                if (phase != Phase.AUTHENTICATING) {
                    listener.onStatus("ignoring AUTH_ACCEPTED in $phase")
                    return
                }
                phase = Phase.ACTIVATING
                write(SibionicsProtocol.buildActivationPacket(), "activation")
                scheduleHandshakeTimeout()
            }

            SibionicsProtocol.ResponseType.TIME_SYNC_NEEDED -> {
                if (phase == Phase.REQUESTING_DATA || phase == Phase.STREAMING) {
                    listener.onStatus("ignoring TIME_SYNC_NEEDED in $phase")
                    return
                }
                write(SibionicsProtocol.buildTimeSyncPacket(), "time-sync")
                scheduleHandshakeTimeout()
            }

            SibionicsProtocol.ResponseType.DATA_REQUESTED -> {
                if (phase == Phase.REQUESTING_DATA || phase == Phase.STREAMING) {
                    listener.onStatus("repeated DATA_REQUESTED ignored")
                    return
                }
                phase = Phase.REQUESTING_DATA
                listener.onStatus("Requesting data")
                write(SibionicsProtocol.buildDataRequestPacket(nextDataRequestIndex()), "data-request")
                scheduleHandshakeTimeout()
            }

            SibionicsProtocol.ResponseType.STREAMING_READY -> {
                // Streaming is push-driven in V120: the sensor sends pages on its own. Writing a
                // request here pokes a sensor that has not asked for one.
                phase = Phase.STREAMING
                listener.onStatus("Streaming")
                scheduleStreamingTimeout()
            }
        }
    }

    /** The Chinese protocol has no push: the driver polls on the sensor's one-minute cadence. */
    private fun sendChineseDataRequest(probing: Boolean) {
        if (probing) {
            phase = Phase.HANDSHAKE
            listener.onStatus("Probing")
            scheduleChineseProbeTimeout()
        } else if (phase != Phase.STREAMING) {
            phase = Phase.REQUESTING_DATA
            listener.onStatus("Requesting data")
            scheduleChineseDataTimeout()
        }
        write(
            SibionicsProtocol.buildChineseDataRequest(nextDataRequestIndex().coerceAtLeast(1), macBytes()),
            "chinese-data-request",
        )
    }

    private data class Sample(
        val index: Int,
        val eventMs: Long,
        val rawMmol: Float,
        val temperatureC: Float,
        val impedance: Float,
        val live: Boolean,
    )

    private fun emitEntries(samples: List<Sample>) {
        if (stopped) return
        if (restartDownloadPending) { listener.onStatus("drop-restart-download-pending"); return }
        if (!handleSessionRestart(samples)) return
        // Every page is journal input, including pages behind the cursor: a backfill fetches
        // exactly those, and the journal de-duplicates by index.
        samples.forEach { sample ->
            if (sample.index <= 0 || sample.eventMs <= 0L || !sample.rawMmol.isFinite() || sample.rawMmol <= 0f) return@forEach
            journal.append(
                SibionicsSourceSample(
                    index = sample.index,
                    timestampMs = sample.eventMs,
                    rawMmol = sample.rawMmol,
                    temperatureC = sample.temperatureC,
                    impedance = sample.impedance,
                    variantId = record.variant.ordinal,
                ),
            )
        }
        val readings = ArrayList<EmittedReading>(samples.size)
        samples.forEach { sample ->
            if (sample.index <= 0 || sample.eventMs <= 0L || !sample.rawMmol.isFinite() || sample.rawMmol <= 0f) { listener.onStatus("drop-input-${sample.index}-${sample.eventMs}-${sample.rawMmol}"); return@forEach }
            if (sample.index < lastIndex) { listener.onStatus("drop-stale-${sample.index}-$lastIndex"); return@forEach }
            val emit = sample.eventMs >= emissionFloorMs
            if (!emit) listener.onStatus("drop-pre-start-${sample.index}")
            if (startTimeMs <= 0L) {
                startTimeMs = sample.eventMs - sample.index * SibionicsConstants.READING_INTERVAL_MS
                registry.saveStartTimeMs(record.sensorId, startTimeMs)
            }
            val stockMmol = if (sample.index <= 1) {
                algorithm.reset()
                algorithm.processStock(sample.rawMmol, sample.temperatureC, sample.index, SibionicsAlgorithmMode.LIVE)
            } else {
                algorithm.processStock(sample.rawMmol, sample.temperatureC, sample.index, SibionicsAlgorithmMode.LIVE)
            }
            val anchors = if (algorithm.calibrationEnabled()) anchorSource.anchors(startTimeMs) else emptyList()
            val displayMmol = algorithm.processPreparedMeasurement(
                stockMmol = stockMmol,
                measurementMmol = algorithm.applyIntegratedCalibration(stockMmol, sample.eventMs, anchors),
                rawMmol = sample.rawMmol,
                temperatureC = sample.temperatureC,
                index = sample.index,
                impedance = sample.impedance,
                eventTimeMs = sample.eventMs,
                calibrationAnchors = anchors,
            )
            val glucoseMgdl = displayMmol * SibionicsConstants.MGDL_PER_MMOLL
            if (!SibionicsConstants.isValidAlgorithmGlucoseMgdl(glucoseMgdl)) { listener.onStatus("drop-glucose-$glucoseMgdl"); return@forEach }
            lastIndex = sample.index + 1
            if (sample.eventMs > lastSeenMs) lastSeenMs = sample.eventMs
            latestRateMgdlPerMin = if (latestReadingTimeMs > 0L &&
                latestGlucoseMgdl.isFinite() &&
                sample.eventMs > latestReadingTimeMs
            ) {
                (glucoseMgdl - latestGlucoseMgdl) / ((sample.eventMs - latestReadingTimeMs) / 60_000f)
            } else {
                Float.NaN
            }
            latestReadingTimeMs = sample.eventMs
            latestGlucoseMgdl = glucoseMgdl
            if (emit) {
                readings += EmittedReading(
                    sampleMs = sample.eventMs,
                    glucoseMgdl = glucoseMgdl,
                    rawMgdl = sample.rawMmol * SibionicsConstants.MGDL_PER_MMOLL,
                    temperatureC = sample.temperatureC,
                    impedance = sample.impedance,
                    index = sample.index,
                    live = sample.live,
                    uncertainty = algorithm.latestUncertaintyMmol()?.scaled(SibionicsConstants.MGDL_PER_MMOLL),
                )
            }
        }
        if (readings.isNotEmpty()) {
            if (backfillRebuildPending) {
                registry.saveLastIndex(record.sensorId, lastIndex)
            } else {
                registry.saveAlgorithmCheckpoint(record.sensorId, lastIndex, algorithm.snapshot())
            }
            listener.onReadings(readings)
            readings.maxOfOrNull { it.sampleMs }?.let { registry.saveEmissionFloor(record.sensorId, it) }
        }
        val hasLive = samples.any { it.live }
        if (hasLive) {
            refreshBatteryIfDue()
            runResetMaintenance(clock())
        }
        advanceJournalBackfill(hasLive)
    }

    /**
     * Where the next page should start. Normally the exact cursor; while the source journal is
     * being backfilled, every other connection fetches the journal gap instead so the live stream
     * is never starved for the length of the transfer.
     */
    internal fun nextDataRequestIndex(): Int {
        val gap = if (protocolMode == SibionicsConstants.ProtocolMode.V120) journalBackfillFromIndex else -1
        val turn = journalBackfillTurn
        if (gap > 0) journalBackfillTurn = !turn
        val index = SibionicsSessionPolicy.dataRequestIndex(
            lastIndex = lastIndex,
            journalGapIndex = gap,
            backfillTurn = turn,
        )
        connectionRequestedBackfillPage = gap > 0 && index == gap && index < lastIndex
        return index
    }

    /**
     * Moves the journal gap forward after a batch. A live sample means this connection has served
     * its purpose, so the next page is worth a fresh one; a history-only page gets a short settle
     * window for the rest of the burst before the same happens.
     */
    private fun advanceJournalBackfill(hasLive: Boolean) {
        val gap = journalBackfillFromIndex
        if (gap < 0) return
        val next = journal.firstMissingIndex(gap, lastIndex)
        if (next == null) {
            journalBackfillFromIndex = -1
            journalBackfillTurn = false
            listener.onStatus("journal-backfill-complete-${lastIndex - 1}")
            if (backfillRebuildPending) {
                rebuildFromJournal(registry.loadAlgorithmSelection(record.sensorId), sensitivity())
            }
            return
        }
        journalBackfillFromIndex = next
        if (protocolMode != SibionicsConstants.ProtocolMode.V120) return
        if (hasLive) {
            reconnect(JOURNAL_BACKFILL_RECONNECT_DELAY_MS)
        } else if (connectionRequestedBackfillPage) {
            handler.removeCallbacks(backfillPageSettleRunnable)
            handler.postDelayed(backfillPageSettleRunnable, JOURNAL_BACKFILL_PAGE_SETTLE_MS)
        }
    }

    private fun reconnect(delayMs: Long) {
        if (stopped) return
        resetBatterySession()
        transport.close()
        transport.connect(delayMs)
    }

    private val backfillPageSettleRunnable = Runnable {
        if (connectionRequestedBackfillPage && journalBackfillFromIndex > 0 && !stopped) {
            reconnect(0L)
        }
    }

    /**
     * Mirrors JugglucoNG's checkSessionRestart(): a transmitter reset restarts its index with the
     * old session's state still in place, so the stale gate would drop the new session forever.
     * Returns false when the proving page must be set aside and the session downloaded from idx=0.
     */
    private fun handleSessionRestart(samples: List<Sample>): Boolean {
        if (samples.isEmpty()) return true
        val sessionSamples = samples.map { SibionicsSessionPolicy.SessionSample(it.index, it.eventMs, it.live) }
        val restartedAtMs = SibionicsSessionPolicy.restartedSessionStartMs(
            samples = sessionSamples,
            knownStartMs = startTimeMs,
            knownCursor = lastIndex,
            lastSeenMs = lastSeenMs,
            isRehydrating = false,
            nowMs = clock(),
        ) ?: return true
        listener.onStatus("session-restart-$restartedAtMs")
        resetBatterySession()
        algorithm.reset()
        journal.clear()
        lastIndex = 0
        lastSeenMs = 0L
        startTimeMs = 0L
        latestGlucoseMgdl = Float.NaN
        latestRateMgdlPerMin = Float.NaN
        latestReadingTimeMs = 0L
        autoResetScheduled = false
        autoResetNotBeforeMs = 0L
        journalBackfillFromIndex = -1
        journalBackfillTurn = false
        connectionRequestedBackfillPage = false
        backfillRebuildPending = false
        registry.saveStartTimeMs(record.sensorId, 0L)
        registry.saveAlgorithmCheckpoint(record.sensorId, 0, algorithm.snapshot())
        registry.clearResetMaintenanceState(record.sensorId)
        listener.onResetSent()
        if (!SibionicsSessionPolicy.shouldDownloadRestartedSessionFromStart(sessionSamples)) return true
        restartDownloadPending = true
        handler.postDelayed(
            {
                if (!stopped) {
                    transport.close()
                    transport.connect(0)
                }
            },
            BACKLOG_RECONNECT_DELAY_MS,
        )
        return false
    }

    companion object {
        const val RECONNECT_DELAY_MS = 8_000L
        const val BACKLOG_RECONNECT_DELAY_MS = 1_500L
        const val BATTERY_READ_TIMEOUT_MS = 3_000L
        const val BATTERY_PERIODIC_INTERVAL_MS = 6L * 60L * 60L * 1000L
        const val AUTO_RESET_BACKOFF_MS = 6L * 60L * 60L * 1000L
        const val RESET_RECONNECT_DELAY_MS = 10_000L
        const val CURRENT_FRESH_MS = 90_000L
        const val MAX_FUTURE_DRIFT_MS = 10L * 60L * 1000L
        const val JOURNAL_BACKFILL_RECONNECT_DELAY_MS = 1_000L
        const val JOURNAL_BACKFILL_PAGE_SETTLE_MS = 5_000L
        const val CHINESE_PROBE_TIMEOUT_MS = 5_000L
        const val CHINESE_DATA_TIMEOUT_MS = 30_000L
        const val HANDSHAKE_TIMEOUT_MS = 15_000L
        const val STREAMING_TIMEOUT_MS = 180_000L
        const val CHINESE_POLL_INTERVAL_MS = 60_000L

        fun create(
            context: Context,
            record: SibionicsRegistry.SensorRecord,
            registry: SibionicsRegistry,
            listener: Listener,
            anchorSource: SibionicsCalibrationAnchorSource = SibionicsCalibrationAnchorSource.None,
        ): SibionicsBleManager {
            lateinit var manager: SibionicsBleManager
            val transport = SibionicsGattClient.create(context.applicationContext, record.sensorId, record.address, object : SibionicsGattClient.Listener {
                override fun onConnected() = Unit
                override fun onServicesReady() = Unit
                override fun onPacket(bytes: ByteArray) = Unit
                override fun onWriteResult(ok: Boolean) = Unit
                override fun onBattery(percent: Int?) = Unit
                override fun onDisconnected(status: Int) = Unit
            })
            manager = SibionicsBleManager(record, registry, transport, listener, context.filesDir, anchorSource)
            return manager
        }
    }
}
