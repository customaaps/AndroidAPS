package app.aaps.plugins.source.sibionics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SibionicsBleManagerProtocolTest {
    private class FakeOps : SibionicsGattClient.Ops {
        val events = mutableListOf<String>()
        override fun connect(): Boolean { events += "connect"; return true }
        override fun disconnect() { events += "disconnect" }
        override fun discoverServices(): Boolean { events += "discover"; return true }
        override fun enableNotifications(): Boolean { events += "notify"; return true }
        override fun write(bytes: ByteArray): Boolean { events += "write:" + bytes.joinToString(",") { it.toString() }; return true }
        override fun readBattery(): Boolean { events += "battery"; return true }
        override fun close() { events += "close" }
    }

    private class RecordingListener : SibionicsBleManager.Listener {
        val readings = mutableListOf<SibionicsBleManager.EmittedReading>()
        val statuses = mutableListOf<String>()
        override fun onReadings(values: List<SibionicsBleManager.EmittedReading>) { readings += values }
        override fun onStatus(status: String) { statuses += status }
        override fun onBattery(percent: Int?) = Unit
        override fun onError(message: String) { statuses += "error:$message" }
        override fun onDisconnected() = Unit
    }

    private class Fixture(
        val clock: () -> Long = System::currentTimeMillis,
    ) {
        val prefs = FakePreferences()
        val registry = SibionicsRegistry(prefs.prefs)
        val record = registry.addSensorAndStart(null, "AA:BB:CC:DD:EE:01", null, SibionicsConstants.Variant.SIBIONICS2, "Sibionics_2_001")
        val ops = FakeOps()
        val listener = RecordingListener()
        val transport = SibionicsGattClient("SIBI:test", ops, object : SibionicsGattClient.Listener {
            override fun onConnected() = Unit
            override fun onServicesReady() = Unit
            override fun onPacket(bytes: ByteArray) = Unit
            override fun onWriteResult(ok: Boolean) = Unit
            override fun onBattery(percent: Int?) = Unit
            override fun onDisconnected(status: Int) = Unit
        })
        val dir = File(System.getProperty("java.io.tmpdir"), "sibionics-test-" + System.nanoTime()).apply { mkdirs() }
        val manager = SibionicsBleManager(record, registry, transport, listener, dir, post = { it.run() }, clock = clock)
    }

    private class Session(
        prefs: FakePreferences,
        registry: SibionicsRegistry,
        record: SibionicsRegistry.SensorRecord,
        dir: File,
        clock: () -> Long = System::currentTimeMillis,
    ) {
        val ops = FakeOps()
        val listener = RecordingListener()
        val transport = SibionicsGattClient("SIBI:test", ops, object : SibionicsGattClient.Listener {
            override fun onConnected() = Unit
            override fun onServicesReady() = Unit
            override fun onPacket(bytes: ByteArray) = Unit
            override fun onWriteResult(ok: Boolean) = Unit
            override fun onBattery(percent: Int?) = Unit
            override fun onDisconnected(status: Int) = Unit
        })
        val manager = SibionicsBleManager(record, registry, transport, listener, dir, post = { it.run() }, clock = clock)

        fun connect() {
            manager.start()
            transport.onEvent(SibionicsGattClient.Event.ConnectionState(transport.generation, 2))
            transport.onEvent(SibionicsGattClient.Event.Services(0))
            transport.onEvent(SibionicsGattClient.Event.NotificationsEnabled(0))
            transport.onEvent(SibionicsGattClient.Event.WriteResult(0))
        }
    }

    private fun v120Frame(index: Int, seconds: Long, rawGlucose: Int = 100): ByteArray {
        val plain = ByteArray(18)
        plain[0] = 17
        plain[1] = 0x08
        plain[2] = 1
        plain[3] = (index and 0xFF).toByte()
        plain[4] = ((index shr 8) and 0xFF).toByte()
        for (i in 0..3) plain[5 + i] = (seconds shr (8 * i)).toByte()
        plain[13] = (rawGlucose and 0xFF).toByte()
        plain[14] = ((rawGlucose shr 8) and 0xFF).toByte()
        plain[15] = 0x20
        plain[17] = SibionicsProtocol.checksum(plain, 17)
        return SibionicsProtocol.encrypt(plain)
    }

    private fun handshakeFrame(response: SibionicsProtocol.ResponseType): ByteArray {
        val plain = ByteArray(5)
        plain[0] = 4
        plain[1] = response.code.toByte()
        plain[4] = SibionicsProtocol.checksum(plain, 4)
        return SibionicsProtocol.encrypt(plain)
    }

    private fun dataRequested(): ByteArray = handshakeFrame(SibionicsProtocol.ResponseType.DATA_REQUESTED)

    private fun streamingReady(): ByteArray = handshakeFrame(SibionicsProtocol.ResponseType.STREAMING_READY)

    /** A valid AA55 Chinese history page holding one record with the given index. */
    private fun chineseDataPage(index: Int, addTimeSeconds: Int = 0, numOfUnreceived: Int = 0): ByteArray {
        val raw = ByteArray(19)
        raw[0] = 0xAA.toByte()
        raw[1] = 0x55
        raw[2] = 0x09
        raw[3] = 1 // count
        raw[4] = ((index shr 8) and 0xFF).toByte(); raw[5] = (index and 0xFF).toByte()
        raw[6] = 0; raw[7] = 0 // temperature
        raw[8] = 0; raw[9] = 0 // impedance
        raw[10] = 0; raw[11] = 0x42 // raw glucose: 66 -> 6.6 mmol/L (u16BE)
        raw[12] = 0; raw[13] = 0 // status
        raw[14] = 0; raw[15] = 0 // numOfUnreceived
        raw[16] = ((addTimeSeconds shr 8) and 0xFF).toByte(); raw[17] = (addTimeSeconds and 0xFF).toByte()
        raw[18] = SibionicsProtocol.checksum(raw, 18)
        return raw
    }

    @Test
    fun reconnectRequestsAndEmitsTheReadingAtTheSavedCursor() {
        val baseSeconds = 1_700_000_000L
        val f = Fixture(clock = { baseSeconds * 1000L })
        f.manager.start()
        f.transport.onEvent(SibionicsGattClient.Event.ConnectionState(f.transport.generation, 2))
        f.transport.onEvent(SibionicsGattClient.Event.Services(0))
        f.transport.onEvent(SibionicsGattClient.Event.NotificationsEnabled(0))
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, v120Frame(5, baseSeconds)))
        assertEquals(1, f.listener.readings.size)
        assertEquals(6, f.registry.loadLastIndex(f.record.sensorId))
        f.manager.stop()

        val s2 = Session(f.prefs, f.registry, f.record, f.dir, clock = { (baseSeconds + 60L) * 1000L })
        s2.connect()
        s2.transport.onEvent(SibionicsGattClient.Event.Packet(s2.transport.generation, dataRequested()))
        val request = SibionicsProtocol.buildDataRequestPacket(6)
        assertTrue("request for the saved cursor missing: " + s2.ops.events, s2.ops.events.any { it == "write:" + request.joinToString(",") { b -> b.toString() } })

        s2.transport.onEvent(SibionicsGattClient.Event.Packet(s2.transport.generation, v120Frame(6, baseSeconds + 60)))
        s2.transport.onEvent(SibionicsGattClient.Event.Packet(s2.transport.generation, v120Frame(6, baseSeconds + 60)))
        assertTrue("statuses=" + s2.listener.statuses, s2.listener.readings.isNotEmpty())
        assertEquals(1, s2.listener.readings.size)
        assertEquals(6, s2.listener.readings[0].index)
        s2.manager.stop()
    }

    @Test
    fun confirmedIndexRestartStartsANewSession() {
        val baseSeconds = 1_700_000_000L
        var nowMs = baseSeconds * 1000L
        val f = Fixture(clock = { nowMs })
        f.manager.start()
        f.transport.onEvent(SibionicsGattClient.Event.ConnectionState(f.transport.generation, 2))
        f.transport.onEvent(SibionicsGattClient.Event.Services(0))
        f.transport.onEvent(SibionicsGattClient.Event.NotificationsEnabled(0))
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, v120Frame(49, baseSeconds)))
        assertEquals(1, f.listener.readings.size)
        assertEquals(50, f.registry.loadLastIndex(f.record.sensorId))
        val previousStart = f.registry.loadStartTimeMs(f.record.sensorId)
        assertTrue(previousStart > 0L)

        // 49 minutes later the transmitter reports the restarted session's first record.
        nowMs = (baseSeconds + 49 * 60L + 30L) * 1000L
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, v120Frame(1, baseSeconds + 49 * 60L)))

        assertTrue("statuses=" + f.listener.statuses, f.listener.readings.size == 2)
        assertEquals(1, f.listener.readings[1].index)
        assertEquals(2, f.registry.loadLastIndex(f.record.sensorId))
        assertTrue(f.registry.loadStartTimeMs(f.record.sensorId) > previousStart)
        f.manager.stop()
    }

    @Test
    fun midSessionRestartPageIsSetAsideAndCursorReset() {
        val baseSeconds = 1_700_000_000L
        var nowMs = baseSeconds * 1000L
        val f = Fixture(clock = { nowMs })
        f.manager.start()
        f.transport.onEvent(SibionicsGattClient.Event.ConnectionState(f.transport.generation, 2))
        f.transport.onEvent(SibionicsGattClient.Event.Services(0))
        f.transport.onEvent(SibionicsGattClient.Event.NotificationsEnabled(0))
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, v120Frame(99, baseSeconds)))
        assertEquals(1, f.listener.readings.size)
        assertEquals(100, f.registry.loadLastIndex(f.record.sensorId))

        // A stale cursor is answered with the restarted sensor's current record: idx 60 implies a
        // session that began after everything already held, so it proves a restart without a live idx<=1.
        nowMs = (baseSeconds + 6_300L) * 1000L
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, v120Frame(60, baseSeconds + 6_000L)))

        assertEquals("statuses=" + f.listener.statuses, 1, f.listener.readings.size)
        assertEquals(0, f.registry.loadLastIndex(f.record.sensorId))
        assertTrue(f.listener.statuses.any { it.startsWith("session-restart-") })

        // The rest of the old link keeps arriving until the reconnect; none of it may leak into the new session.
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, v120Frame(61, baseSeconds + 6_060L)))
        assertEquals(1, f.listener.readings.size)
        assertTrue(f.listener.statuses.any { it == "drop-restart-download-pending" })
        f.manager.stop()
    }

    @Test
    fun v120HandshakeSendsTheVariantAuthPacket() {
        val f = Fixture()
        f.manager.start()
        f.transport.onEvent(SibionicsGattClient.Event.ConnectionState(f.transport.generation, 2))
        f.transport.onEvent(SibionicsGattClient.Event.Services(0))
        f.transport.onEvent(SibionicsGattClient.Event.NotificationsEnabled(0))

        val key = SibionicsProtocol.deriveSessionKey(SibionicsConstants.Variant.SIBIONICS2)
        val expected = SibionicsProtocol.buildAuthPacket(SibionicsConstants.macBytes("AA:BB:CC:DD:EE:01"), key!!)
        assertTrue(f.ops.events.any { it == "write:" + expected.joinToString(",") { b -> b.toString() } })
        f.manager.stop()
    }

    @Test
    fun v120MarkerSwitchesChineseStartToV120() {
        val prefs = FakePreferences()
        val registry = SibionicsRegistry(prefs.prefs)
        val record = registry.addSensorAndStart(null, "AA:BB:CC:DD:EE:01", null, SibionicsConstants.Variant.EU, "Sibionics2_001")
        val ops = FakeOps()
        val transport = SibionicsGattClient("SIBI:test", ops, object : SibionicsGattClient.Listener {
            override fun onConnected() = Unit
            override fun onServicesReady() = Unit
            override fun onPacket(bytes: ByteArray) = Unit
            override fun onWriteResult(ok: Boolean) = Unit
            override fun onBattery(percent: Int?) = Unit
            override fun onDisconnected(status: Int) = Unit
        })
        val dir = File(System.getProperty("java.io.tmpdir"), "sibionics-test-" + System.nanoTime()).apply { mkdirs() }
        val manager = SibionicsBleManager(record, registry, transport, RecordingListener(), dir, post = { it.run() })
        manager.start()
        transport.onEvent(SibionicsGattClient.Event.ConnectionState(transport.generation, 2))
        // The EU variant starts with the Chinese probe; a V120 marker must flip the parser.
        transport.onEvent(SibionicsGattClient.Event.Packet(transport.generation, byteArrayOf(0x23, 0xF7.toByte(), 0x6F, 0xD9.toByte(), 0xF4.toByte())))
        assertEquals(SibionicsConstants.ProtocolMode.V120, registry.loadProtocolMode(record.sensorId))
        manager.stop()
    }

    @Test
    fun v120DataFrameProducesAnMgdlReading() {
        val seconds = 1_700_000_000L
        val f = Fixture(clock = { seconds * 1000L })
        f.manager.start()
        f.transport.onEvent(SibionicsGattClient.Event.ConnectionState(f.transport.generation, 2))
        f.transport.onEvent(SibionicsGattClient.Event.Services(0))
        f.transport.onEvent(SibionicsGattClient.Event.NotificationsEnabled(0))

        val plain = ByteArray(18)
        plain[0] = 17
        plain[1] = 0x08
        plain[2] = 1 // count
        plain[3] = 2; plain[4] = 0 // index 2
        for (i in 0..3) plain[5 + i] = (seconds shr (8 * i)).toByte() // timestamp seconds
        plain[9] = 0; plain[10] = 0       // temperature 0.0 C
        plain[11] = 0; plain[12] = 0      // impedance
        plain[13] = 100; plain[14] = 0    // raw glucose 10.0 mmol/L
        plain[15] = 0x20                  // trend flags
        plain[16] = 0                     // reindex: live
        val sum = (0..16).sumOf { plain[it].toInt() and 0xFF }
        plain[17] = ((-sum) and 0xFF).toByte()
        val parsed = SibionicsProtocol.parseV120(SibionicsProtocol.encrypt(plain))
        assertTrue("frame parsed as $parsed", parsed is SibionicsProtocol.ParseResult.V120Data)
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, SibionicsProtocol.encrypt(plain)))

        assertTrue("statuses=" + f.listener.statuses, f.listener.readings.isNotEmpty())
        assertEquals(1, f.listener.readings.size)
        assertEquals(2, f.listener.readings[0].index)
        assertTrue(f.listener.readings[0].glucoseMgdl > 0f)
        assertEquals(180f, f.listener.readings[0].rawMgdl, 0.001f)
        f.manager.stop()
    }

    private fun SibionicsBleManager.handshakeSession(ops: FakeOps, transport: SibionicsGattClient) {
        start()
        transport.onEvent(SibionicsGattClient.Event.ConnectionState(transport.generation, 2))
        transport.onEvent(SibionicsGattClient.Event.Services(0))
        transport.onEvent(SibionicsGattClient.Event.NotificationsEnabled(0))
        transport.onEvent(SibionicsGattClient.Event.WriteResult(0))
        // auth accepted -> activation
        transport.onEvent(SibionicsGattClient.Event.Packet(transport.generation, handshakeFrame(SibionicsProtocol.ResponseType.AUTH_ACCEPTED)))
        transport.onEvent(SibionicsGattClient.Event.WriteResult(0))
    }

    private fun requestWrites(ops: FakeOps): Int {
        val cursorWrite = "write:" + SibionicsProtocol.buildDataRequestPacket(0).joinToString(",") { b -> b.toString() }
        return ops.events.count { it == cursorWrite }
    }

    @Test
    fun repeatedDataRequestedProducesASingleFetchRequest() {
        val f = Fixture(clock = { 1_700_000_000_000L })
        f.manager.handshakeSession(f.ops, f.transport)
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, dataRequested()))
        assertEquals(1, requestWrites(f.ops))

        // The sensor repeats DATA_REQUESTED when a request never landed; the driver must not
        // answer each repetition with a fresh request (the reconnect-storm failure mode).
        repeat(3) {
            f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, dataRequested()))
            f.transport.onEvent(SibionicsGattClient.Event.WriteResult(0))
        }
        assertEquals(1, requestWrites(f.ops))
        f.manager.stop()
    }

    @Test
    fun streamingReadyDoesNotWriteADataRequest() {
        val f = Fixture(clock = { 1_700_000_000_000L })
        f.manager.handshakeSession(f.ops, f.transport)
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, streamingReady()))
        assertEquals(0, requestWrites(f.ops))
        f.manager.stop()
    }

    @Test
    fun aa55ChineseDataIsHandledEvenWhenThePersistedModeIsV120() {
        val prefs = FakePreferences()
        val registry = SibionicsRegistry(prefs.prefs)
        val record = registry.addSensorAndStart(null, "AA:BB:CC:DD:EE:02", null, SibionicsConstants.Variant.EU, "Sibionics2_002")
        registry.saveProtocolMode(record.sensorId, SibionicsConstants.ProtocolMode.V120)
        val ops = FakeOps()
        val listener = RecordingListener()
        val transport = SibionicsGattClient("SIBI:test", ops, object : SibionicsGattClient.Listener {
            override fun onConnected() = Unit
            override fun onServicesReady() = Unit
            override fun onPacket(bytes: ByteArray) = Unit
            override fun onWriteResult(ok: Boolean) = Unit
            override fun onBattery(percent: Int?) = Unit
            override fun onDisconnected(status: Int) = Unit
        })
        val dir = File(System.getProperty("java.io.tmpdir"), "sibionics-test-" + System.nanoTime()).apply { mkdirs() }
        val nowMs = 1_700_000_000_000L
        val manager = SibionicsBleManager(record, registry, transport, listener, dir, post = { it.run() }, clock = { nowMs })
        manager.start()
        transport.onEvent(SibionicsGattClient.Event.ConnectionState(transport.generation, 2))
        transport.onEvent(SibionicsGattClient.Event.Services(0))
        transport.onEvent(SibionicsGattClient.Event.NotificationsEnabled(0))
        // A Chinese-protocol sensor answering a V120-persisted session: the AA55 frame routes to
        // the Chinese parser regardless of the recorded protocol mode.
        transport.onEvent(SibionicsGattClient.Event.Packet(transport.generation, chineseDataPage(index = 12)))

        assertEquals("statuses=" + listener.statuses, 1, listener.readings.size)
        assertEquals(12, listener.readings[0].index)
        assertEquals(SibionicsConstants.ProtocolMode.CHINESE, registry.loadProtocolMode(record.sensorId))
        manager.stop()
    }

    @Test
    fun readingsFromBeforeTheDriverStartedAreProcessedButNotEmitted() {
        val t0 = 1_700_000_000_000L
        val f = Fixture(clock = { t0 })
        f.manager.handshakeSession(f.ops, f.transport)
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, dataRequested()))

        val baseSeconds = t0 / 1000L
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, v120Frame(5, baseSeconds - 120)))
        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, v120Frame(6, baseSeconds - 60)))
        assertEquals(0, f.listener.readings.size)
        assertEquals("statuses=" + f.listener.statuses, 2, f.listener.statuses.count { it.startsWith("drop-pre-start-") })

        f.transport.onEvent(SibionicsGattClient.Event.Packet(f.transport.generation, v120Frame(7, baseSeconds + 60)))
        assertEquals(1, f.listener.readings.size)
        assertEquals(7, f.listener.readings[0].index)
        // The cursor advanced across every processed sample, dropped or not.
        assertEquals(8, f.registry.loadLastIndex(f.record.sensorId))
        f.manager.stop()
    }

    @Test
    fun aPersistedEmissionFloorLetsReadingsFromWhileTheAppWasDeadThrough() {
        val t0 = 1_700_000_000_000L
        val prefs = FakePreferences()
        val registry = SibionicsRegistry(prefs.prefs)
        val record = registry.addSensorAndStart(null, "AA:BB:CC:DD:EE:01", null, SibionicsConstants.Variant.SIBIONICS2, "Sibionics_2_001")
        // The previous run inserted readings up to three minutes before "now", then died.
        registry.saveEmissionFloor(record.sensorId, t0 - 180_000L)
        val ops = FakeOps()
        val listener = RecordingListener()
        val transport = SibionicsGattClient("SIBI:test", ops, object : SibionicsGattClient.Listener {
            override fun onConnected() = Unit
            override fun onServicesReady() = Unit
            override fun onPacket(bytes: ByteArray) = Unit
            override fun onWriteResult(ok: Boolean) = Unit
            override fun onBattery(percent: Int?) = Unit
            override fun onDisconnected(status: Int) = Unit
        })
        val dir = File(System.getProperty("java.io.tmpdir"), "sibionics-test-" + System.nanoTime()).apply { mkdirs() }
        val manager = SibionicsBleManager(record, registry, transport, listener, dir, post = { it.run() }, clock = { t0 })
        manager.handshakeSession(ops, transport)
        transport.onEvent(SibionicsGattClient.Event.Packet(transport.generation, dataRequested()))

        val baseSeconds = t0 / 1000L
        // Older than the persisted floor: still dropped as pre-start history.
        transport.onEvent(SibionicsGattClient.Event.Packet(transport.generation, v120Frame(4, baseSeconds - 240)))
        // Newer than the floor: recorded while the app was dead, so they are emitted.
        transport.onEvent(SibionicsGattClient.Event.Packet(transport.generation, v120Frame(5, baseSeconds - 120)))
        transport.onEvent(SibionicsGattClient.Event.Packet(transport.generation, v120Frame(6, baseSeconds - 60)))

        assertEquals("statuses=" + listener.statuses, 2, listener.readings.size)
        assertEquals(listOf(5, 6), listener.readings.map { it.index })
        // The floor advances to the newest emitted reading for the next restart.
        assertEquals(t0 - 60_000L, registry.loadEmissionFloor(record.sensorId))
        manager.stop()
    }
}
