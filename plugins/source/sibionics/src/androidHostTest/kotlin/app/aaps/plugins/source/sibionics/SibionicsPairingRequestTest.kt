package app.aaps.plugins.source.sibionics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SibionicsPairingRequestTest {

    private val pairing = SibionicsPairingRequest.Pairing("qr", "AA:BB:CC:DD:EE:01", "eu")

    @Test
    fun submitDeliversThePairingToTheRunningPlugin() {
        var submitted = 0
        SibionicsPairingRequest.onSubmitted = { submitted++ }
        SibionicsPairingRequest.submit(pairing)
        assertEquals(1, submitted)
        assertEquals(pairing, SibionicsPairingRequest.pending)
        SibionicsPairingRequest.pending = null
        SibionicsPairingRequest.onSubmitted = null
    }

    @Test
    fun submitWithoutARunningPluginStaysPendingForTheNextStart() {
        SibionicsPairingRequest.pending = null
        SibionicsPairingRequest.onSubmitted = null
        SibionicsPairingRequest.submit(pairing)
        assertEquals(pairing, SibionicsPairingRequest.pending)
        SibionicsPairingRequest.pending = null
        assertNull(SibionicsPairingRequest.pending)
    }

    @Test
    fun theCallbackIsOptional() {
        SibionicsPairingRequest.onSubmitted = null
        SibionicsPairingRequest.pending = null
        SibionicsPairingRequest.submit(pairing)
        assertTrue(SibionicsPairingRequest.pending == pairing)
        SibionicsPairingRequest.pending = null
    }

    @Test
    fun activationReachesTheRunningPlugin() {
        var activated: String? = null
        SibionicsPairingRequest.onActivate = { activated = it }
        SibionicsPairingRequest.activate("SIBI:test")
        assertEquals("SIBI:test", activated)
        SibionicsPairingRequest.onActivate = null
    }

    @Test
    fun activationWithoutARunningPluginIsANoOp() {
        SibionicsPairingRequest.onActivate = null
        SibionicsPairingRequest.activate("SIBI:test")
    }

    @Test
    fun pairedRecordsComeFromTheRunningPlugin() {
        SibionicsPairingRequest.recordsProvider = {
            listOf(
                SibionicsPairingRequest.RecordSummary("SIBI:a", "Sensor A", active = true),
                SibionicsPairingRequest.RecordSummary("SIBI:b", "Sensor B", active = false),
            )
        }
        val records = SibionicsPairingRequest.pairedRecords()
        assertEquals(2, records.size)
        assertTrue(records[0].active)
        assertTrue(!records[1].active)
        SibionicsPairingRequest.recordsProvider = null
        assertTrue(SibionicsPairingRequest.pairedRecords().isEmpty())
    }
}
