package app.aaps.plugins.source.sibionics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SibionicsGattClientTest {

    private class FakeOps : SibionicsGattClient.Ops {
        val events = mutableListOf<String>()
        var writeResult = true
        var connectResult = true
        var discoverResult = true
        var notifyResult = true
        var battery = 64

        override fun connect(): Boolean { events += "connect"; return connectResult }
        override fun disconnect() { events += "disconnect" }
        override fun discoverServices(): Boolean { events += "discover"; return discoverResult }
        override fun enableNotifications(): Boolean { events += "notify"; return notifyResult }
        override fun write(bytes: ByteArray): Boolean { events += "write:" + bytes.joinToString(","); return true }
        override fun readBattery(): Boolean { events += "battery-read"; return true }
        override fun close() { events += "close" }
    }

    private class RecordingListener : SibionicsGattClient.Listener {
        val events = mutableListOf<String>()
        override fun onConnected() { events += "connected" }
        override fun onServicesReady() { events += "ready" }
        override fun onPacket(bytes: ByteArray) { events += "packet:" + bytes.joinToString(",") }
        override fun onWriteResult(ok: Boolean) { events += "writeResult:$ok" }
        override fun onBattery(percent: Int?) { events += "battery:$percent" }
        override fun onDisconnected(status: Int) { events += "disconnected:$status" }
        override fun onError(message: String) { events += "error:$message" }
    }

    @Test
    fun servicesAreDiscoveredAndNotificationsEnabledInOrder() {
        val ops = FakeOps()
        val listener = RecordingListener()
        val client = SibionicsGattClient("SIBI:test", ops, listener)
        client.connect(0)

        client.onEvent(SibionicsGattClient.Event.ConnectionState(client.generation, 2))
        client.onEvent(SibionicsGattClient.Event.Services(0))
        client.onEvent(SibionicsGattClient.Event.NotificationsEnabled(0))

        assertEquals(listOf("connect", "discover", "notify"), ops.events)
        assertEquals(listOf("connected", "ready"), listener.events)
    }

    @Test
    fun aFailedConnectIsReportedInsteadOfStayingSilent() {
        val ops = FakeOps().apply { connectResult = false }
        val listener = RecordingListener()
        val client = SibionicsGattClient("SIBI:test", ops, listener)

        client.connect(0)

        assertEquals(listOf("connect"), ops.events)
        assertTrue(listener.events.contains("error:Sibionics connect failed"))
    }

    @Test
    fun aFailedDiscoveryRequestBecomesAnErrorAndAReconnectableDisconnect() {
        val ops = FakeOps().apply { discoverResult = false }
        val listener = RecordingListener()
        val client = SibionicsGattClient("SIBI:test", ops, listener)
        client.connect(0)

        client.onEvent(SibionicsGattClient.Event.ConnectionState(client.generation, 2))

        assertTrue(listener.events.contains("error:Sibionics service discovery request failed"))
        assertTrue(listener.events.contains("disconnected:0"))
        assertTrue(ops.events.contains("disconnect"))
    }

    @Test
    fun aNonSuccessDiscoveryStatusBecomesAnErrorAndADisconnect() {
        val ops = FakeOps()
        val listener = RecordingListener()
        val client = SibionicsGattClient("SIBI:test", ops, listener)
        client.connect(0)
        client.onEvent(SibionicsGattClient.Event.ConnectionState(client.generation, 2))

        client.onEvent(SibionicsGattClient.Event.Services(133))

        assertTrue(listener.events.contains("error:Sibionics service discovery failed: 133"))
        assertTrue(listener.events.contains("disconnected:0"))
        assertFalse(listener.events.contains("ready"))
    }

    @Test
    fun failedNotificationSetupIsReportedInsteadOfHangingTheHandshake() {
        val ops = FakeOps().apply { notifyResult = false }
        val listener = RecordingListener()
        val client = SibionicsGattClient("SIBI:test", ops, listener)
        client.connect(0)
        client.onEvent(SibionicsGattClient.Event.ConnectionState(client.generation, 2))

        client.onEvent(SibionicsGattClient.Event.Services(0))

        assertTrue(listener.events.contains("error:Sibionics notifications not enabled"))
        assertTrue(listener.events.contains("disconnected:0"))
        assertFalse(listener.events.contains("ready"))
    }

    @Test
    fun aNonSuccessNotificationStatusBecomesAnErrorAndADisconnect() {
        val ops = FakeOps()
        val listener = RecordingListener()
        val client = SibionicsGattClient("SIBI:test", ops, listener)
        client.connect(0)
        client.onEvent(SibionicsGattClient.Event.ConnectionState(client.generation, 2))
        client.onEvent(SibionicsGattClient.Event.Services(0))

        client.onEvent(SibionicsGattClient.Event.NotificationsEnabled(133))

        assertTrue(listener.events.contains("error:Sibionics notification setup failed: 133"))
        assertTrue(listener.events.contains("disconnected:0"))
        assertFalse(listener.events.contains("ready"))
    }

    @Test
    fun staleGenerationPacketsAndCallbacksAreRejected() {
        val listener = RecordingListener()
        val client = SibionicsGattClient("SIBI:test", FakeOps(), listener)
        client.connect(0)
        val oldGeneration = client.generation

        client.disconnect()
        assertFalse(client.generation == oldGeneration)
        client.onEvent(SibionicsGattClient.Event.Packet(oldGeneration, byteArrayOf(1, 2)))
        client.onEvent(SibionicsGattClient.Event.ConnectionState(oldGeneration, 2))

        assertFalse(listener.events.any { it.startsWith("packet") })
        assertFalse(listener.events.any { it == "connected" })
    }

    @Test
    fun onlyOneWriteIsInFlightUntilTheResultArrives() {
        val ops = FakeOps()
        val client = SibionicsGattClient("SIBI:test", ops, RecordingListener())
        client.connect(0)
        client.onEvent(SibionicsGattClient.Event.ConnectionState(client.generation, 2))
        client.onEvent(SibionicsGattClient.Event.Services(0))
        client.onEvent(SibionicsGattClient.Event.NotificationsEnabled(0))

        assertTrue(client.write(byteArrayOf(1)))
        assertTrue(client.write(byteArrayOf(2)))
        assertEquals(1, ops.events.count { it.startsWith("write:") })

        client.onEvent(SibionicsGattClient.Event.WriteResult(0))
        assertEquals(2, ops.events.count { it.startsWith("write:") })
        client.onEvent(SibionicsGattClient.Event.WriteResult(0))
        assertEquals(2, ops.events.count { it.startsWith("write:") })
    }

    @Test
    fun notificationsAndBatteryAreForwardedToTheListener() {
        val ops = FakeOps()
        val listener = RecordingListener()
        val client = SibionicsGattClient("SIBI:test", ops, listener)
        client.connect(0)
        client.onEvent(SibionicsGattClient.Event.ConnectionState(client.generation, 2))
        client.onEvent(SibionicsGattClient.Event.Services(0))
        client.onEvent(SibionicsGattClient.Event.NotificationsEnabled(0))

        client.onEvent(SibionicsGattClient.Event.Packet(client.generation, byteArrayOf(0xAA.toByte(), 0x55.toByte())))
        client.onEvent(SibionicsGattClient.Event.Battery(client.generation, ops.battery))

        assertTrue(listener.events.contains("packet:-86,85"))
        assertTrue(listener.events.contains("battery:64"))
    }
}
