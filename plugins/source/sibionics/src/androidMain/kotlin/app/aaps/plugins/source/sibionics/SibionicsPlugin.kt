package app.aaps.plugins.source.sibionics

import android.Manifest
import android.content.Context
import android.os.Build
import app.aaps.core.data.model.GV
import app.aaps.core.data.model.SourceSensor
import app.aaps.core.data.model.TrendArrow
import app.aaps.core.data.plugin.PluginType
import app.aaps.core.data.ue.Sources
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.plugin.PermissionGroup
import app.aaps.core.interfaces.plugin.PluginBase
import app.aaps.core.interfaces.plugin.PluginBaseWithPreferences
import app.aaps.core.interfaces.plugin.PluginDescription
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.source.BgSource
import app.aaps.core.keys.BooleanKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.ui.compose.icons.IcGenericCgm
import app.aaps.core.ui.compose.preference.PreferenceSubScreenDef
import app.aaps.plugins.source.sibionics.keys.SibionicsAdvancedKey
import app.aaps.plugins.source.sibionics.keys.SibionicsPluginKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.IntKey
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding
import kotlinx.coroutines.runBlocking

/** Native Sibionics BG source: owns the driver lifecycle and inserts values into AAPS. */
@ContributesIntoMap(AppScope::class, binding = binding<PluginBase>())
@IntKey(252)
@SingleIn(AppScope::class)
@Inject
class SibionicsPlugin(
    private val context: Context,
    aapsLogger: AAPSLogger,
    rh: TextResolver,
    private val prefs: Preferences,
    config: Config,
    private val aapsNotifications: NotificationManager,
    private val persistenceLayer: PersistenceLayer,
    private val activePlugin: ActivePlugin,
) : PluginBaseWithPreferences(
    PluginDescription()
        .mainType(PluginType.BGSOURCE)
        .icon(IcGenericCgm)
        .pluginName(TextRef.AndroidRes(R.string.sibionics))
        .description(TextRef.AndroidRes(R.string.description_source_sibionics))
        .composeContent { SibionicsPluginComposeContent() }
        .preferencesVisibleInSimpleMode(false),
    SibionicsPluginKey.entries.toList(),
    aapsLogger,
    rh,
    prefs,
    aapsNotifications,
), BgSource {

    private val registry = SibionicsRegistry(prefs)
    private var manager: SibionicsBleManager? = null

    override fun getPreferenceScreenContent(): PreferenceSubScreenDef = PreferenceSubScreenDef(
        key = "bg_source_settings",
        title = pluginDescription.pluginName!!,
        items = listOf(
            BooleanKey.BgSourceUploadToNs,
            SibionicsAdvancedKey.AlgorithmSelection,
            SibionicsAdvancedKey.SensitivityOverride,
            SibionicsAdvancedKey.AutoResetDays,
        ),
        icon = pluginDescription.icon,
    )

    /**
     * The standard AAPS permission sheet covers the headless driver path: without a granted
     * BLUETOOTH_CONNECT (Android 12+) connectGatt throws SecurityException and a boot-time
     * auto-reconnect would crash the app. The setup activity asks for the same pair itself.
     */
    override fun requiredPermissions(): List<PermissionGroup> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) listOf(
            PermissionGroup(
                permissions = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT),
                rationaleTitle = TextRef.AndroidRes(R.string.sibionics_permission_bluetooth_title),
                rationaleDescription = TextRef.AndroidRes(R.string.sibionics_permission_bluetooth_description),
            )
        ) else emptyList()

    @Volatile
    override var sensorBatteryLevel: Int = 0

    private var driverListener: SibionicsPluginListener? = null

    override fun hasSensorError(): Boolean = driverListener?.sensorError ?: false

    override suspend fun onStart() {
        super.onStart()
        if (!isEnabled()) return
        SibionicsLogBridge.install(aapsLogger)
        consumePairingRequest()
        SibionicsPairingRequest.onSubmitted = { onPairingSubmitted() }
        SibionicsPairingRequest.recordsProvider = { pairedRecords() }
        SibionicsPairingRequest.onActivate = { activateSensor(it) }
        startDriver()
    }

    /** Runs on the main thread when the setup screen hands a new pairing over. */
    private fun onPairingSubmitted() {
        consumePairingRequest()
        startDriver()
    }

    private fun pairedRecords(): List<SibionicsPairingRequest.RecordSummary> {
        val activeId = registry.activeSensorId()
        return registry.persistedRecords().map { record ->
            SibionicsPairingRequest.RecordSummary(
                sensorId = record.sensorId,
                display = record.displayName.ifBlank { record.shortCode },
                active = record.sensorId == activeId,
            )
        }
    }

    /** Runs on the main thread when the setup screen activates an already paired record. */
    private fun activateSensor(sensorId: String) {
        if (registry.findRecord(sensorId) == null) return
        registry.setActiveSensorId(sensorId)
        startDriver()
    }

    private fun startDriver() {
        val record = registry.activeRecord() ?: pairFromPreferences() ?: return
        manager?.stop()
        manager = null
        applyAdvancedSettings(record.sensorId)
        warnAboutDuplicateSiAppSource()
        val listener = SibionicsPluginListener(
            notifications = aapsNotifications,
            signalLostText = context.getString(R.string.sibionics_signal_lost),
            sensorExpiredText = context.getString(R.string.sibionics_sensor_expired),
            resetReminderText = { hours -> context.getString(R.string.sibionics_reset_reminder_text, hours) },
            resetNowAction = TextRef.AndroidRes(R.string.sibionics_reset_now),
            postponeAction = TextRef.AndroidRes(R.string.sibionics_reset_postpone),
            log = { status -> aapsLogger.debug(LTag.BGSOURCE) { "Sibionics: $status" } },
            onValues = { readings ->
                runBlocking { persistenceLayer.insertCgmSourceData(Sources.Sibionics, buildGlucoseValues(readings), emptyList(), null) }
            },
            onBatteryLevel = { sensorBatteryLevel = it },
            onResetNow = { manager?.requestReset() },
            onPostponeReset = { until ->
                registry.postponeReset(record.sensorId, until)
                registry.markResetReminderShown(record.sensorId, System.currentTimeMillis())
            },
        )
        driverListener = listener
        manager = SibionicsBleManager.create(
            context = context,
            record = record,
            registry = registry,
            listener = listener,
            anchorSource = AapsCalibrationAnchorSource(persistenceLayer),
        ).also { it.start() }
    }

    override suspend fun onStop() {
        SibionicsPairingRequest.onSubmitted = null
        SibionicsPairingRequest.recordsProvider = null
        SibionicsPairingRequest.onActivate = null
        manager?.stop()
        manager = null
        driverListener = null
        SibionicsLogBridge.uninstall()
        super.onStop()
    }

    private fun consumePairingRequest() {
        val pairing = SibionicsPairingRequest.pending ?: return
        SibionicsPairingRequest.pending = null
        prefs.put(SibionicsPluginKey.QrPayload, pairing.qrPayload)
        prefs.put(SibionicsPluginKey.BleAddress, pairing.bleAddress)
        prefs.put(SibionicsPluginKey.Variant, pairing.variantId)
        registry.addSensorAndStart(
            pairing.qrPayload,
            pairing.bleAddress,
            null,
            variantFromId(pairing.variantId),
            null,
        )
    }

    internal fun applyAdvancedSettings(sensorId: String) {
        val selectionId = prefs.get(SibionicsAdvancedKey.AlgorithmSelection).toIntOrNull()
        if (selectionId != null) {
            registry.saveAlgorithmSelection(sensorId, SibionicsAlgorithmSelection.fromStorage(selectionId))
        }
        val sensitivity = prefs.get(SibionicsAdvancedKey.SensitivityOverride).toFloatOrNull()
        registry.saveAlgorithmSensitivityOverride(sensorId, sensitivity)
        val autoResetDays = prefs.get(SibionicsAdvancedKey.AutoResetDays).toIntOrNull()
        if (autoResetDays != null) registry.saveAutoResetDays(sensorId, autoResetDays)
    }

    private fun variantFromId(id: String): SibionicsConstants.Variant =
        SibionicsPairingValidation.variantOf(id)

    private fun pairFromPreferences(): SibionicsRegistry.SensorRecord? {
        val qr = prefs.get(SibionicsPluginKey.QrPayload)
        val address = prefs.get(SibionicsPluginKey.BleAddress)
        if (qr.isBlank()) return null
        val variant = when (prefs.get(SibionicsPluginKey.Variant)) {
            SibionicsPluginKey.VARIANT_HEMATONIX -> SibionicsConstants.Variant.HEMATONIX
            SibionicsPluginKey.VARIANT_CHINESE -> SibionicsConstants.Variant.CHINESE
            SibionicsPluginKey.VARIANT_SIBIONICS2 -> SibionicsConstants.Variant.SIBIONICS2
            SibionicsPluginKey.VARIANT_GS3 -> SibionicsConstants.Variant.GS3
            else -> SibionicsConstants.Variant.EU
        }
        return registry.addSensorAndStart(qr, address, null, variant, null)
    }

    private fun warnAboutDuplicateSiAppSource() {
        val enabledNames = runCatching {
            activePlugin.getPluginsList().filter { it.isEnabled() }.mapNotNull { it::class.simpleName }
        }.getOrDefault(emptyList())
        if (SibionicsSourceConflict.hasDuplicateSource(enabledNames)) {
            aapsNotifications.post(NotificationId.SIBIONICS_DUPLICATE_SOURCE, context.getString(R.string.sibionics_duplicate_source))
        }
    }

    internal fun buildGlucoseValues(readings: List<SibionicsBleManager.EmittedReading>): List<GV> =
        readings.map { reading ->
            GV(
                timestamp = reading.sampleMs,
                value = reading.glucoseMgdl.toDouble(),
                raw = reading.rawMgdl.toDouble(),
                noise = null,
                trendArrow = TrendArrow.NONE,
                sourceSensor = SourceSensor.SIBIONICS_NATIVE,
            )
        }
}

/**
 * Forwards the ported corpus' [SibionicsLog] facade to `AAPSLogger` under the BG source tag.
 * Installed while the plugin runs; with no sink the corpus calls are no-ops.
 */
internal object SibionicsLogBridge {

    fun install(aapsLogger: AAPSLogger) {
        SibionicsLog.sink = { level, tag, message ->
            val text = if (tag.isNullOrBlank()) message else "$tag: $message"
            when (level) {
                SibionicsLog.DEBUG -> aapsLogger.debug(LTag.BGSOURCE, text)
                SibionicsLog.WARN -> aapsLogger.warn(LTag.BGSOURCE, text)
                SibionicsLog.ERROR -> aapsLogger.error(LTag.BGSOURCE, text)
                else -> aapsLogger.info(LTag.BGSOURCE, text)
            }
        }
    }

    fun uninstall() {
        SibionicsLog.sink = null
    }
}
