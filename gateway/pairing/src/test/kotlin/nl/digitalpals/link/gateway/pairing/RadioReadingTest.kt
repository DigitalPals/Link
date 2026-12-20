package nl.digitalpals.link.gateway.pairing

import android.telephony.CellInfo
import android.telephony.ServiceState
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import nl.digitalpals.link.gateway.contract.Rat
import nl.digitalpals.link.gateway.contract.Service
import nl.digitalpals.link.gateway.contract.encode
import nl.digitalpals.link.gateway.contract.Report
import nl.digitalpals.link.gateway.contract.Selection
import nl.digitalpals.link.gateway.contract.Signal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioReadingTest {
    private val none = CellInfo.UNAVAILABLE
    private val lte = CellSignal(-98, -11, 9)
    private val nr = CellSignal(-88, -12, 15)

    @Test fun serviceStatesMapToFixedWords() {
        for ((state, word) in listOf(
            ServiceState.STATE_IN_SERVICE to Service.inService, ServiceState.STATE_OUT_OF_SERVICE to Service.out,
            ServiceState.STATE_EMERGENCY_ONLY to Service.emergency, ServiceState.STATE_POWER_OFF to Service.off,
            null to Service.unknown, 42 to Service.unknown,
        )) assertEquals("$state", word, RadioReading(state, false, 2).radio().service)
    }

    @Test fun networkKindsIncludingFiveGOnAFourGAnchor() {
        fun rat(type: Int, override: Int = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE, voice: Int = TelephonyManager.NETWORK_TYPE_UNKNOWN,
                state: Int = ServiceState.STATE_IN_SERVICE) = RadioReading(state, false, 3, type, override, voice).radio().rat
        assertEquals(Rat.nr, rat(TelephonyManager.NETWORK_TYPE_NR))
        assertEquals(Rat.lte, rat(TelephonyManager.NETWORK_TYPE_LTE))
        assertEquals(Rat.lte, rat(TelephonyManager.NETWORK_TYPE_LTE, TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA))
        assertEquals(Rat.nr_nsa, rat(TelephonyManager.NETWORK_TYPE_LTE, TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA))
        assertEquals(Rat.nr_nsa, rat(TelephonyManager.NETWORK_TYPE_LTE, TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED))
        assertEquals(Rat.umts, rat(TelephonyManager.NETWORK_TYPE_HSPAP))
        assertEquals(Rat.umts, rat(TelephonyManager.NETWORK_TYPE_UMTS))
        assertEquals(Rat.gsm, rat(TelephonyManager.NETWORK_TYPE_EDGE))
        assertEquals(Rat.gsm, rat(TelephonyManager.NETWORK_TYPE_GSM))
        // No data network kind (mobile data off, or Wi-Fi calling): the voice network's.
        assertEquals(Rat.lte, rat(TelephonyManager.NETWORK_TYPE_UNKNOWN, voice = TelephonyManager.NETWORK_TYPE_LTE))
        assertEquals(Rat.lte, rat(TelephonyManager.NETWORK_TYPE_IWLAN, voice = TelephonyManager.NETWORK_TYPE_LTE))
        assertEquals(Rat.unknown, rat(TelephonyManager.NETWORK_TYPE_IWLAN))
        // Without service and without a kind: none.
        assertEquals(Rat.none, rat(TelephonyManager.NETWORK_TYPE_UNKNOWN, state = ServiceState.STATE_OUT_OF_SERVICE))
        assertEquals(Rat.none, rat(TelephonyManager.NETWORK_TYPE_UNKNOWN, state = ServiceState.STATE_POWER_OFF))
    }

    @Test fun signalNumbersOnlyForFourAndFiveGAndInRange() {
        val inService = ServiceState.STATE_IN_SERVICE
        val four = RadioReading(inService, false, 3, TelephonyManager.NETWORK_TYPE_LTE, lte = lte, nr = nr).radio()
        assertEquals(listOf(-98, -11, 9), listOf(four.rsrp, four.rsrq, four.sinr))
        val sa = RadioReading(inService, false, 4, TelephonyManager.NETWORK_TYPE_NR, lte = lte, nr = nr).radio()
        assertEquals(listOf(-88, -12, 15), listOf(sa.rsrp, sa.rsrq, sa.sinr))
        // On a 4G anchor the 4G cell's, the 5G one's when there's no 4G reading.
        val nsa = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA
        assertEquals(-98, RadioReading(inService, false, 3, TelephonyManager.NETWORK_TYPE_LTE, nsa, lte = lte, nr = nr).radio().rsrp)
        assertEquals(-88, RadioReading(inService, false, 3, TelephonyManager.NETWORK_TYPE_LTE, nsa, nr = nr).radio().rsrp)
        // 3G: none at all.
        val three = RadioReading(inService, false, 2, TelephonyManager.NETWORK_TYPE_UMTS, lte = lte).radio()
        assertEquals(listOf(null, null, null), listOf(three.rsrp, three.rsrq, three.sinr))
        // Unavailable or out of range: left out, one by one.
        val odd = RadioReading(inService, false, 1, TelephonyManager.NETWORK_TYPE_LTE, lte = CellSignal(none, -50, 41)).radio()
        assertEquals(listOf(null, null, null), listOf(odd.rsrp, odd.rsrq, odd.sinr))
        val edge = RadioReading(inService, false, 1, TelephonyManager.NETWORK_TYPE_NR, nr = CellSignal(-156, 20, -23)).radio()
        assertEquals(listOf(-156, 20, -23), listOf(edge.rsrp, edge.rsrq, edge.sinr))
    }

    @Test fun barsAndRoaming() {
        assertEquals(0, RadioReading(ServiceState.STATE_IN_SERVICE, false, null).radio().level)
        assertEquals(4, RadioReading(ServiceState.STATE_IN_SERVICE, false, 9).radio().level)
        assertEquals(0, RadioReading(ServiceState.STATE_IN_SERVICE, false, -1).radio().level)
        assertTrue(RadioReading(ServiceState.STATE_IN_SERVICE, true, 2).radio().roaming)
        assertFalse(RadioReading(ServiceState.STATE_IN_SERVICE, false, 2).radio().roaming)
    }

    /** Whatever Android says, the sample is one the contract accepts and carries no identifier. */
    @Test fun everyReadingEncodesWithinTheContract() {
        val types = (0..20).toList()
        val overrides = (0..5).toList()
        val states = listOf(null, 0, 1, 2, 3, 7)
        val cells = listOf(null, lte, nr, CellSignal(none, none, none), CellSignal(-200, 100, -100))
        val nonce = "gIGCg4SFhoeIiYqLjI2Oj5CRkpOUlZaXmJmam5ydnp8"
        for (type in types) for (override in overrides) for (state in states) for (cell in cells) {
            val radio = RadioReading(state, false, 3, type, override, TelephonyManager.NETWORK_TYPE_UNKNOWN, cell, cell).radio()
            val raw = encode(Report(nonce, Selection.matched, Signal.ready, Signal.ready, Signal.ready, Signal.ready, radio = radio))
                .decodeToString()
            val fields = raw.substringAfter("\"radio\":{").substringBefore("}").split(',').map { it.substringBefore(':').trim('"') }
            assertTrue(raw, fields.all { it in setOf("service", "level", "rat", "rsrp", "rsrq", "sinr", "roaming") })
        }
        assertNull(RadioReading(1, false, 0).radio().rsrp)
    }
}
