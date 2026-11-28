package app.aaps.plugins.source.sibionics

import android.Manifest
import android.content.Context
import android.os.Build
import app.aaps.core.data.model.SourceSensor
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.plugins.source.sibionics.keys.SibionicsAdvancedKey
import app.aaps.plugins.source.sibionics.keys.SibionicsPluginKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock

class SibionicsPluginTest {

    private fun plugin(prefs: FakePreferences): SibionicsPlugin =
        SibionicsPlugin(
            mock(Context::class.java),
            mock(AAPSLogger::class.java),
            mock(TextResolver::class.java),
            prefs.prefs,
            mock(Config::class.java),
            mock(NotificationManager::class.java),
            mock(PersistenceLayer::class.java),
            mock(ActivePlugin::class.java),
        )

    @Test
    fun emittedMgdlValuesReachGlucoseValuesWithoutAnotherConversion() {
        val values = plugin(FakePreferences()).buildGlucoseValues(
            listOf(SibionicsBleManager.EmittedReading(1_700_000_000L, 123.4f, 98.7f, 34f, 0f, 2, true)),
        )
        assertEquals(1, values.size)
        assertEquals(123.4, values[0].value, 0.0001)
        assertEquals(98.7, values[0].raw ?: 0.0, 0.0001)
        assertEquals(SourceSensor.SIBIONICS_NATIVE, values[0].sourceSensor)
    }

    @Test
    fun advancedSettingsAreAppliedToTheActiveSensor() {
        val prefs = FakePreferences()
        val plugin = plugin(prefs)
        val record = SibionicsRegistry(prefs.prefs).addSensorAndStart(null, "AA:BB:CC:DD:EE:01", null, SibionicsConstants.Variant.EU, "Sibionics2_001")
        prefs.store[SibionicsAdvancedKey.AlgorithmSelection.key] = SibionicsAlgorithmSelection.ADAPTIVE_V2.storageId.toString()
        prefs.store[SibionicsAdvancedKey.SensitivityOverride.key] = "1.73"
        prefs.store[SibionicsAdvancedKey.AutoResetDays.key] = "300"

        plugin.applyAdvancedSettings(record.sensorId)

        val registry = SibionicsRegistry(prefs.prefs)
        assertEquals(SibionicsAlgorithmSelection.ADAPTIVE_V2, registry.loadAlgorithmSelection(record.sensorId))
        assertEquals(1.73f, registry.loadAlgorithmSensitivityOverride(record.sensorId) ?: 0f, 0.0001f)
        assertEquals(300, registry.loadAutoResetDays(record.sensorId))
    }

    @Test
    fun defaultAlgorithmSelectionIsStock() {
        val prefs = FakePreferences()
        val record = SibionicsRegistry(prefs.prefs).addSensorAndStart(null, "AA:BB:CC:DD:EE:01", null, SibionicsConstants.Variant.EU, "Sibionics2_001")
        assertEquals(SibionicsAlgorithmSelection.STOCK, SibionicsRegistry(prefs.prefs).loadAlgorithmSelection(record.sensorId))
        assertTrue(SibionicsPluginKey.QrPayload.key == "sibionics_qr_payload")
    }

    @Test
    fun bluetoothRuntimePermissionsAreDeclaredOnAndroidTwelveAndLater() {
        val permissions = plugin(FakePreferences()).requiredPermissions()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            assertEquals(1, permissions.size)
            assertTrue(permissions[0].permissions.contains(Manifest.permission.BLUETOOTH_SCAN))
            assertTrue(permissions[0].permissions.contains(Manifest.permission.BLUETOOTH_CONNECT))
            assertTrue(!permissions[0].special)
        } else {
            assertTrue(permissions.isEmpty())
        }
    }
}
