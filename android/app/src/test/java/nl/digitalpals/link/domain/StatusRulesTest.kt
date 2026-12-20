package nl.digitalpals.link.domain

import java.time.Instant
import java.time.ZoneId
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.GatewayBattery
import nl.digitalpals.link.api.GatewayRadio
import nl.digitalpals.link.api.GatewayRadioBucket
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.StatusResponse
import nl.digitalpals.link.domain.StatusRules.Bars
import nl.digitalpals.link.domain.StatusRules.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What GET /v1/status means on the Status screen and in the top bars' signal (contract 4.11). */
class StatusRulesTest {
    private val zone: ZoneId = ZoneId.of("Europe/Amsterdam")
    private val now: Instant = Instant.parse("2033-05-18T03:33:20Z")

    private fun fixture(name: String) = LinkJson.decodeFromString(StatusResponse.serializer(), RepoFiles.fixture(name))

    private val good = fixture("status_response.json")
    private val noService = fixture("status_response_no_service.json")
    private val noGateway = fixture("status_response_no_gateway.json")

    @Test
    fun barsShowOnlyWithAPairedGateway() {
        assertEquals(Bars(3, "4G", noService = false, dim = false), StatusRules.bars(good.gateway, stale = false))
        assertEquals("Pixel signal: 3 of 4 bars, 4G", StatusRules.bars(good.gateway, stale = false)!!.description)
        assertEquals(Bars(3, "4G", noService = false, dim = true), StatusRules.bars(good.gateway, stale = true))
        assertEquals(Bars(0, null, noService = true, dim = false), StatusRules.bars(noService.gateway, stale = false))
        assertEquals("Pixel: no mobile service", StatusRules.bars(noService.gateway, stale = false)!!.description)
        assertNull(StatusRules.bars(noGateway.gateway, stale = false))
        assertNull(StatusRules.bars(null, stale = false))
        // Offline: no radio, empty and dimmed.
        val offline = good.gateway.copy(online = false, radio = null, battery = null)
        assertEquals(Bars(0, null, noService = false, dim = true), StatusRules.bars(offline, stale = false))
        assertEquals("Pixel signal not known", StatusRules.bars(offline, stale = false)!!.description)
        // 5G on 4G shows as 5G, like the phone's own status bar.
        val nsa = good.gateway.copy(radio = good.gateway.radio!!.copy(rat = GatewayRadio.RAT_NR_NSA, level = 4))
        assertEquals(Bars(4, "5G", noService = false, dim = false), StatusRules.bars(nsa, stale = false))
        // Emergency only counts as no service.
        val emergency = good.gateway.copy(radio = good.gateway.radio!!.copy(service = GatewayRadio.SERVICE_EMERGENCY))
        assertTrue(StatusRules.bars(emergency, stale = false)!!.noService)
    }

    @Test
    fun networkNames() {
        assertEquals(listOf("5G", "5G", "4G", "3G", "2G", null, null), listOf("nr", "nr_nsa", "lte", "umts", "gsm", "none", "unknown").map(StatusRules::shortName))
        assertEquals("5G with 4G", StatusRules.networkName("nr_nsa"))
        assertEquals("Not known", StatusRules.networkName("6g"))
    }

    @Test
    fun mobileLine() {
        assertEquals(StatusRules.Row("Mobile line", "Good signal · 4G", Tone.GOOD), StatusRules.mobile(good.gateway))
        assertEquals("RSRP\u00a0\u221298\u00a0dBm · RSRQ\u00a0\u221211\u00a0dB · SINR\u00a09\u00a0dB", StatusRules.details(good.gateway.radio))
        assertEquals(StatusRules.Row("Mobile line", "No service", Tone.BAD), StatusRules.mobile(noService.gateway))
        assertNull(StatusRules.details(noService.gateway.radio))
        val roaming = good.gateway.copy(radio = good.gateway.radio!!.copy(roaming = true))
        assertEquals(StatusRules.Row("Mobile line", "Good signal · 4G · Roaming", Tone.WARN), StatusRules.mobile(roaming))
        val weak = good.gateway.copy(radio = good.gateway.radio!!.copy(level = 1))
        assertEquals(Tone.WARN, StatusRules.mobile(weak).tone)
        // Calls and texts go only through the Pixel: without one paired, the mobile line is red.
        assertEquals(StatusRules.Row("Mobile line", "No Gateway paired", Tone.BAD), StatusRules.mobile(noGateway.gateway))
        assertEquals("Not known while the Pixel is offline", StatusRules.mobile(good.gateway.copy(online = false, radio = null)).value)
    }

    @Test
    fun theStripPutsEachBucketInItsSlot() {
        val slots = StatusRules.strip(good.gateway.radioHistory, now)
        assertEquals(288, slots.size)
        // 03:30 is the newest slot, 03:10 four slots before it; 03:25 has no sample.
        assertEquals(Tone.GOOD, slots[287])
        assertNull(slots[286])
        assertEquals(Tone.BAD, slots[285])
        assertEquals(Tone.GOOD, slots[284])
        assertEquals(Tone.GOOD, slots[283])
        assertEquals(4, slots.count { it != null })
        // A bucket more than 24 hours old, or from the future, has no slot.
        val far = listOf(GatewayRadioBucket("2033-05-17T03:30:00Z", 3, 3, "lte", false), GatewayRadioBucket("2033-05-18T04:00:00Z", 3, 3, "lte", false))
        assertTrue(StatusRules.strip(far, now).all { it == null })
        val weak = listOf(GatewayRadioBucket("2033-05-18T03:30:00Z", 1, 3, "lte", false))
        assertEquals(Tone.WARN, StatusRules.strip(weak, now).last())
        // History that starts after the strip does says since when.
        assertEquals("No service for 5 minutes since 05:10", StatusRules.stripSummary(good.gateway.radioHistory, now, zone))
        assertEquals("In service since 05:30", StatusRules.stripSummary(weak, now, zone))
        val yesterday = listOf(GatewayRadioBucket("2033-05-17T21:40:00Z", 3, 3, "lte", false)) + weak
        assertEquals("In service since yesterday 23:40", StatusRules.stripSummary(yesterday, now, zone))
        // A whole day of history: no start time.
        val day = listOf(GatewayRadioBucket("2033-05-17T03:35:00Z", 3, 3, "lte", false)) + weak
        assertEquals("In service the whole time", StatusRules.stripSummary(day, now, zone))
        val dayWithGap = listOf(GatewayRadioBucket("2033-05-17T03:35:00Z", 0, 3, "lte", true)) + weak
        assertEquals("No service for 5 minutes", StatusRules.stripSummary(dayWithGap, now, zone))
        assertTrue(StatusRules.stripSummary(emptyList(), now, zone).startsWith("No history yet"))
    }

    @Test
    fun pixelServerAndPhones() {
        assertEquals(StatusRules.Row("Connection", "Online", Tone.GOOD), StatusRules.pixel(good.gateway, now, zone))
        val offline = good.gateway.copy(online = false)
        assertEquals(StatusRules.Row("Connection", "Offline · last seen 05:33 · 10 min ago", Tone.BAD), StatusRules.pixel(offline, now.plusSeconds(600), zone))
        assertEquals(StatusRules.Row("Battery", "78 % · Charging", Tone.GOOD), StatusRules.battery(good.gateway.battery))
        assertEquals(StatusRules.Row("Temperature", "30.4 °C", Tone.GOOD), StatusRules.temperature(good.gateway.battery))
        assertEquals("−0.5 °C", StatusRules.temperature(GatewayBattery(50, "full", -5)).value)
        assertEquals(Tone.WARN, StatusRules.temperature(GatewayBattery(50, "full", 452)).tone)
        assertEquals(Tone.WARN, StatusRules.battery(GatewayBattery(12, "unplugged", 250)).tone)
        // The battery's health and care from a Gateway that reports them; none from an older one.
        assertEquals(
            StatusRules.Row("Battery health", "Good · 312 cycles · Limited to 80%", Tone.GOOD),
            StatusRules.batteryHealth(good.gateway.battery),
        )
        assertNull(StatusRules.batteryHealth(GatewayBattery(50, "full", 250)))
        val cold = good.gateway.battery!!.copy(health = GatewayBattery.HEALTH_COLD)
        assertEquals(Tone.WARN, StatusRules.batteryHealth(cold)!!.tone)
        // A Pixel that can't limit its charge needs a look too, as on the iPhone.
        val unlimited = good.gateway.battery!!.copy(care = GatewayBattery.CARE_UNAVAILABLE, careLimitPercent = null)
        assertEquals(StatusRules.Row("Battery health", "Good · 312 cycles · Can't limit charging", Tone.WARN), StatusRules.batteryHealth(unlimited))
        assertEquals(Tone.WARN, StatusRules.pixelTone(good.gateway.copy(battery = unlimited)))
        assertEquals(Tone.GOOD, StatusRules.batteryHealth(good.gateway.battery!!.copy(care = GatewayBattery.CARE_OFF))!!.tone)
        assertEquals(Tone.WARN, StatusRules.pixelTone(good.gateway.copy(battery = cold)))
        assertEquals(Tone.GOOD, StatusRules.pixelTone(good.gateway))
        assertEquals(Tone.WARN, StatusRules.pixelTone(noService.gateway))
        assertEquals(Tone.BAD, StatusRules.pixelTone(offline))
        assertEquals(Tone.BAD, StatusRules.pixelTone(noGateway.gateway))
        assertEquals(StatusRules.Row("Connection", "No Gateway paired", Tone.BAD), StatusRules.pixel(noGateway.gateway, now, zone))

        assertEquals(StatusRules.Row("Calls", "Through the Pixel · registered", Tone.GOOD), StatusRules.line(good.line))
        assertEquals(Tone.GOOD, StatusRules.serverTone(good.server, good.line))
        assertEquals(Tone.BAD, StatusRules.serverTone(noService.server, noService.line))
        assertEquals(Tone.BAD, StatusRules.serverTone(noGateway.server, noGateway.line))
        assertEquals(StatusRules.Row("Asterisk", "Not connected", Tone.BAD), StatusRules.asterisk(noGateway.server))
        assertEquals(listOf("The Pixel has no mobile signal. Calls to your number go to voicemail."), StatusRules.issues(noService.line))
        // The route is the Pixel's also while no Gateway is paired; there is no other, so an older
        // server's FRITZ!Box route isn't named.
        assertEquals(StatusRules.Row("Calls", "Through the Pixel · not checked", Tone.NONE), StatusRules.line(noGateway.line))
        assertEquals(StatusRules.Row("Calls", "Route not known · registered", Tone.GOOD), StatusRules.line(good.line.copy(route = "fritzbox")))
        assertEquals("Since 21:00", StatusRules.upSince(good.server.copy(startedAt = "2033-05-17T19:00:00Z"), Instant.parse("2033-05-17T20:00:00Z"), zone))

        assertEquals(StatusRules.Row("Pixel 9 (this phone)", "Android · 0.13.0 (13) · Can ring", Tone.GOOD), StatusRules.phone(good.phones[0]))
        assertEquals(Tone.GOOD, StatusRules.phonesTone(good.phones))
        assertEquals(Tone.WARN, StatusRules.phonesTone(noService.phones))
        assertTrue(StatusRules.phone(noService.phones.last()).value.endsWith("Can't ring: push not set up"))
    }
}
