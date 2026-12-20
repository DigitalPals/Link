package nl.digitalpals.link.store

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.AppEnrollmentCodeRequest
import nl.digitalpals.link.api.Dated
import nl.digitalpals.link.api.DevicesResponse
import nl.digitalpals.link.api.EnrollmentCodeResponse
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.PairingPinRequest
import nl.digitalpals.link.api.PairingStatus
import nl.digitalpals.link.domain.LanPairing
import nl.digitalpals.link.api.PhoneView
import nl.digitalpals.link.api.UpdateDeviceRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings › Phones against a fake Link (contract 4.13): the check's gate, changes, refusals, and access ending. */
@OptIn(ExperimentalCoroutinesApi::class)
class PhonesControllerTest {
    private companion object {
        /** Link's clock at its answers; this phone's runs 30 s behind. */
        val LINK_NOW: Instant = Instant.parse("2033-05-18T03:33:16Z")
        val BASE: Long = LINK_NOW.toEpochMilli() - 30_000

        val PHONES = LinkJson.decodeFromString(DevicesResponse.serializer(), RepoFiles.fixture("devices_response.json")).devices
        val CODE = LinkJson.decodeFromString(EnrollmentCodeResponse.serializer(), RepoFiles.fixture("enrollment_code_response.json"))
        const val IPHONE = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d"
        const val ME = "3f6c1d2e-8a4b-4c5d-9e6f-7a8b9c0d1e2f"
        const val OLD = "c4d5e6f7-0a1b-4c2d-8e3f-405162738495"
    }

    private class FakeLink : PhonesBackend {
        var phones: List<PhoneView> = PHONES
        val next = ArrayDeque<Exception>()
        var hold: CompletableDeferred<Unit>? = null
        var lists = 0
        val updates = mutableListOf<Pair<String, UpdateDeviceRequest>>()
        val revokes = mutableListOf<String>()
        val codes = mutableListOf<AppEnrollmentCodeRequest>()

        /** GET /v1/pairing: a mode, or what it throws (null: an older Link's 404). */
        var pairing: Any? = null
        var holdStatus: CompletableDeferred<Unit>? = null
        val pins = mutableListOf<PairingPinRequest>()
        val pinRefusals = ArrayDeque<Exception>()

        override suspend fun list(): Dated<DevicesResponse> {
            lists++
            // Link's list as it was when asked: a held answer is an old one.
            val asked = phones
            hold?.await()
            next.removeFirstOrNull()?.let { throw it }
            return Dated(DevicesResponse(asked), LINK_NOW)
        }

        override suspend fun update(deviceId: String, request: UpdateDeviceRequest): PhoneView {
            updates += deviceId to request
            hold?.await()
            next.removeFirstOrNull()?.let { throw it }
            val p = phones.single { it.deviceId == deviceId }
            val q = p.copy(name = request.name ?: p.name, enabled = request.enabled ?: p.enabled, pushReady = (request.enabled ?: p.enabled) && p.pushReady)
            phones = phones.map { if (it.deviceId == deviceId) q else it }
            return q
        }

        override suspend fun revoke(deviceId: String) {
            revokes += deviceId
            next.removeFirstOrNull()?.let { throw it }
            phones = phones.filterNot { it.deviceId == deviceId }
        }

        override suspend fun code(request: AppEnrollmentCodeRequest): Dated<EnrollmentCodeResponse> {
            codes += request
            hold?.await()
            next.removeFirstOrNull()?.let { throw it }
            // Link's answer: expires_at is 10 minutes after Link's own clock.
            return Dated(CODE.copy(expiresAt = LINK_NOW.plusSeconds(600).toString()), LINK_NOW)
        }

        override suspend fun pairing(): PairingStatus = when (val p = pairing) {
            null -> throw ApiException(404, "not_found")
            is Exception -> throw p
            else -> {
                holdStatus?.await()
                PairingStatus(p as String)
            }
        }

        override suspend fun setPin(request: PairingPinRequest) {
            pins += request
            hold?.await()
            pinRefusals.removeFirstOrNull()?.let { throw it }
            pairing = "join"
        }
    }

    private class Rig(scope: TestScope) {
        val link = FakeLink()
        var signedOut = 0
        val ctl = PhonesController(scope.backgroundScope, { link }, { BASE + scope.testScheduler.currentTime }) { signedOut++ }
        val state get() = ctl.state.value

        fun phone(id: String) = state.phones!!.single { it.deviceId == id }
    }

    private fun TestScope.unlocked(): Rig {
        val r = Rig(this)
        r.ctl.unlock()
        runCurrent()
        return r
    }

    @Test
    fun nothingIsReadBeforeTheCheck() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        assertEquals(0, r.link.lists)
        assertNull(r.state.phones)
        // The probe asks whether Link has phones at all, and keeps no list.
        r.ctl.probe()
        runCurrent()
        assertEquals(1, r.link.lists)
        assertNull(r.state.phones)
        assertFalse(r.state.notFound)
        r.ctl.unlock()
        runCurrent()
        assertEquals(PHONES, r.state.phones)
        assertEquals(LINK_NOW, r.state.serverNow(BASE))
    }

    @Test
    fun anOlderLinkHidesPhones() = runTest {
        val r = Rig(this)
        r.link.next += ApiException(404, "not_found")
        r.ctl.probe()
        runCurrent()
        assertTrue(r.state.notFound)
    }

    @Test
    fun lockingDropsTheListTheCodeAndLateAnswers() = runTest {
        val r = unlocked()
        assertTrue(r.ctl.makeCode("Work iPhone"))
        runCurrent()
        assertNotNull(r.state.code)
        // The app goes to the background.
        r.ctl.lock()
        assertFalse(r.state.unlocked)
        assertNull(r.state.phones)
        assertNull(r.state.code)
        // A read on its way when it locked is dropped.
        r.ctl.unlock()
        r.link.hold = CompletableDeferred()
        r.ctl.refresh()
        r.ctl.lock()
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertNull(r.state.phones)
        // A code on its way is dropped too.
        r.link.hold = null
        r.link.pairing = "locked"
        r.ctl.unlock()
        runCurrent()
        r.link.hold = CompletableDeferred()
        r.ctl.makeCode("Work iPhone")
        runCurrent()
        r.ctl.lock()
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertNull(r.state.code)
    }

    @Test
    fun disableAndEnableAnotherPhone() = runTest {
        val r = unlocked()
        r.ctl.setEnabled(r.phone(IPHONE), false)
        assertEquals(IPHONE, r.state.busy)
        assertFalse(r.state.canAct)
        runCurrent()
        assertEquals(IPHONE to UpdateDeviceRequest(enabled = false), r.link.updates.single())
        assertFalse(r.phone(IPHONE).enabled)
        assertNull(r.state.busy)
        r.ctl.setEnabled(r.phone(OLD), true)
        runCurrent()
        assertTrue(r.phone(OLD).enabled)
    }

    @Test
    fun thisPhoneCantBeDisabledOrRemovedHere() = runTest {
        val r = unlocked()
        r.ctl.setEnabled(r.phone(ME), false)
        assertEquals("That's this phone", r.state.problem?.title)
        r.ctl.askRemove(r.phone(ME))
        assertNull(r.state.ask)
        r.ctl.remove(r.phone(ME))
        runCurrent()
        assertTrue(r.link.updates.isEmpty())
        assertTrue(r.link.revokes.isEmpty())
        // Link's own refusal reads the same, should another path reach it.
        r.link.next += ApiException(409, "device_self")
        r.ctl.setEnabled(r.phone(IPHONE), false)
        runCurrent()
        assertEquals("That's this phone", r.state.problem?.title)
    }

    @Test
    fun removeAsksFirstThenGoesFromTheList() = runTest {
        val r = unlocked()
        r.ctl.askRemove(r.phone(OLD))
        assertEquals(PhoneAsk.Remove(r.phone(OLD)), r.state.ask)
        r.ctl.remove(r.phone(OLD))
        runCurrent()
        assertNull(r.state.ask)
        assertEquals(listOf(OLD), r.link.revokes)
        assertEquals(listOf(IPHONE, ME), r.state.phones!!.map { it.deviceId })
    }

    @Test
    fun aChangeDuringAReadReadsAgainAfterIt() = runTest {
        val r = unlocked()
        val hold = CompletableDeferred<Unit>()
        r.link.hold = hold
        // A notice starts a read; Link's answer is on its way with the list as it was.
        r.ctl.onServerChanged()
        runCurrent()
        r.link.hold = null
        r.ctl.remove(r.phone(OLD))
        runCurrent()
        assertEquals(listOf(OLD), r.link.revokes)
        assertNull(r.state.phones!!.find { it.deviceId == OLD })
        // The old answer lands after the change: the read asked for by the change follows it.
        hold.complete(Unit)
        runCurrent()
        assertEquals(3, r.link.lists)
        assertNull("a removed phone doesn't come back", r.state.phones!!.find { it.deviceId == OLD })
        assertEquals(2, r.state.phones!!.size)
    }

    /** While the read after a change is on its way, the older answer isn't shown: a removed phone doesn't flash back. */
    @Test
    fun anAnswerOlderThanAChangeIsNeverShown() = runTest {
        val r = unlocked()
        val first = CompletableDeferred<Unit>()
        r.link.hold = first
        r.ctl.onServerChanged()
        runCurrent()
        r.link.hold = null
        r.ctl.remove(r.phone(OLD))
        runCurrent()
        assertNull(r.state.phones!!.find { it.deviceId == OLD })
        // The read after the change is held too: the old answer lands while it waits.
        val second = CompletableDeferred<Unit>()
        r.link.hold = second
        first.complete(Unit)
        runCurrent()
        assertEquals(3, r.link.lists)
        assertNull("the old answer isn't shown", r.state.phones!!.find { it.deviceId == OLD })
        second.complete(Unit)
        runCurrent()
        assertEquals(2, r.state.phones!!.size)
    }

    @Test
    fun renameSendsTheTrimmedNameOnly() = runTest {
        val r = unlocked()
        assertFalse(r.ctl.rename(r.phone(OLD), "  "))
        assertTrue(r.ctl.rename(r.phone(OLD), "  Kitchen phone "))
        runCurrent()
        assertEquals(OLD to UpdateDeviceRequest(name = "Kitchen phone"), r.link.updates.single())
        assertEquals("Kitchen phone", r.phone(OLD).name)
        // The same name sends nothing.
        r.ctl.rename(r.phone(OLD), "Kitchen phone")
        runCurrent()
        assertEquals(1, r.link.updates.size)
    }

    @Test
    fun aCodeShowsWithItsExpiryOnThisPhonesClock() = runTest {
        val r = unlocked()
        r.ctl.askAdd()
        assertEquals(PhoneAsk.Add, r.state.ask)
        assertTrue(r.ctl.makeCode(" Work iPhone "))
        assertEquals(PhonesState.ADDING, r.state.busy)
        runCurrent()
        assertEquals(AppEnrollmentCodeRequest("Work iPhone"), r.link.codes.single())
        val code = r.state.code!!
        // Ten minutes from now on this phone's clock, though it runs 30 s behind Link's.
        assertEquals(BASE + 600_000, code.expiresAtMs)
        assertEquals("10.42.0.66", code.host)
        assertFalse(code.toString().contains(CODE.code))
        r.ctl.closeCode()
        assertNull(r.state.code)
    }

    @Test
    fun awayFromHomeSaysOnlyOnHomeWifi() = runTest {
        val r = unlocked()
        r.link.next += ApiException(403, "home_lan_only")
        r.ctl.makeCode("Work iPhone")
        runCurrent()
        assertNull(r.state.code)
        assertEquals("Only on home Wi-Fi", r.state.problem?.title)
        assertNull(r.state.busy)
    }

    @Test
    fun refusalsAndFailures() = runTest {
        val r = unlocked()
        r.link.next += ApiException(409, "device_limit_reached")
        r.ctl.setEnabled(r.phone(OLD), true)
        runCurrent()
        assertEquals("Too many phones", r.state.problem?.title)
        r.link.next += IOException("no route")
        r.ctl.setEnabled(r.phone(OLD), true)
        runCurrent()
        assertEquals("Can't reach Link", r.state.problem?.title)
        // Gone meanwhile: said, and the list is read again.
        val reads = r.link.lists
        r.link.next += ApiException(404, "not_found")
        r.ctl.setEnabled(r.phone(IPHONE), false)
        runCurrent()
        assertEquals("That phone is gone", r.state.problem?.title)
        assertEquals(reads + 1, r.link.lists)
    }

    @Test
    fun pausedAndSignedOut() = runTest {
        val r = unlocked()
        r.link.next += ApiException(403, "device_disabled")
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.paused)
        assertFalse(r.state.canAct)
        r.link.next += ApiException(401, "unauthorized")
        r.ctl.refresh()
        runCurrent()
        assertEquals(1, r.signedOut)
        r.ctl.clear()
        assertEquals(PhonesState(), r.state)
    }

    // ---- the PIN new phones join with -----------------------------------------------------------

    private fun Rig.type(digits: String) = digits.forEach(ctl::pinDigit)

    @Test
    fun thePinsStatusComesWithTheList() = runTest {
        // An older Link: no PIN row, Add a phone as before.
        val old = unlocked()
        assertNull(old.state.pin)
        assertTrue(old.state.showAdd)

        val r = Rig(this)
        r.link.pairing = "join"
        r.ctl.unlock()
        runCurrent()
        assertEquals(LanPairing.PinStatus.SET, r.state.pin)
        // With a PIN, phones join at home with it: no codes to make here.
        assertFalse(r.state.showAdd)
        assertTrue(r.state.canEditPin)

        // Away from home Link won't say; what it said at home stays.
        r.link.pairing = ApiException(403, "home_lan_only")
        r.ctl.refresh()
        runCurrent()
        assertEquals(LanPairing.PinStatus.SET, r.state.pin)
        r.ctl.lock()
        assertNull(r.state.pin)
        r.ctl.unlock()
        runCurrent()
        assertEquals(LanPairing.PinStatus.AWAY, r.state.pin)
        assertTrue(r.state.showAdd)
        assertFalse(r.state.canEditPin)
    }

    @Test
    fun aPinSetElsewhereClosesAnOpenInvitation() = runTest {
        val r = Rig(this)
        r.link.pairing = "locked"
        r.ctl.unlock()
        runCurrent()
        assertTrue(r.ctl.makeCode("Work phone"))
        runCurrent()
        assertNotNull(r.state.code)
        r.link.pairing = "join"
        r.ctl.onServerChanged()
        runCurrent()
        assertNull(r.state.code)
        assertFalse(r.state.showAdd)
        r.ctl.askAdd()
        assertNull(r.state.ask)
        assertFalse(r.ctl.makeCode("Other phone"))
        assertEquals(1, r.link.codes.size)
    }

    @Test
    fun aLateStatusCannotUndoThePinJustSaved() = runTest {
        val r = Rig(this)
        r.link.pairing = "locked"
        r.ctl.unlock()
        runCurrent()
        r.ctl.startPinEdit()
        r.link.holdStatus = CompletableDeferred()
        r.ctl.onServerChanged()
        runCurrent()
        r.type("135790135790")
        runCurrent()
        assertTrue(r.state.pinSaved)
        r.link.holdStatus!!.complete(Unit)
        runCurrent()
        assertEquals(LanPairing.PinStatus.SET, r.state.pin)
        assertFalse(r.state.showAdd)
    }

    @Test
    fun setTheFirstPin() = runTest {
        val r = Rig(this)
        r.link.pairing = "locked"
        r.ctl.unlock()
        runCurrent()
        assertEquals(LanPairing.PinStatus.NOT_SET, r.state.pin)
        r.ctl.startPinEdit()
        assertEquals(PinEdit(change = false, stage = PinEditStage.NEW), r.state.pinEdit)
        r.type("2468")
        r.ctl.pinDelete()
        assertEquals(3, r.state.pinEdit!!.entered)
        r.type("810")
        assertEquals(PinEditStage.AGAIN, r.state.pinEdit!!.stage)
        // A different second time: the new PIN again, nothing sent.
        r.type("246811")
        assertEquals(PinEditStage.NEW, r.state.pinEdit!!.stage)
        assertEquals(LanPairing.NO_MATCH_NEW, r.state.pinEdit!!.error)
        assertTrue(r.link.pins.isEmpty())
        r.type("135790")
        r.type("135790")
        runCurrent()
        assertEquals(listOf(PairingPinRequest("135790")), r.link.pins)
        assertNull(r.state.pinEdit)
        assertEquals(LanPairing.PinStatus.SET, r.state.pin)
        assertTrue(r.state.pinSaved)
        assertFalse(r.state.toString().contains("135790"))
    }

    @Test
    fun changingThePinAsksForTheCurrentOne() = runTest {
        val r = Rig(this)
        r.link.pairing = "join"
        r.ctl.unlock()
        runCurrent()
        r.ctl.startPinEdit()
        assertEquals(PinEditStage.CURRENT, r.state.pinEdit!!.stage)
        r.link.pinRefusals += ApiException(403, "forbidden")
        r.type("000000")
        r.type("112233")
        r.type("112233")
        runCurrent()
        assertEquals(listOf(PairingPinRequest("112233", "000000")), r.link.pins)
        // Wrong: the current PIN again, nothing kept.
        assertEquals(PinEditStage.CURRENT, r.state.pinEdit!!.stage)
        assertEquals(LanPairing.WRONG_CURRENT, r.state.pinEdit!!.error)
        assertEquals(0, r.state.pinEdit!!.entered)
        r.type("654321")
        r.type("012345")
        r.type("012345")
        runCurrent()
        assertEquals(PairingPinRequest("012345", "654321"), r.link.pins.last())
        assertNull(r.state.pinEdit)
        assertTrue(r.state.pinSaved)
    }

    @Test
    fun someoneSetAPinMeanwhile() = runTest {
        val r = Rig(this)
        r.link.pairing = "locked"
        r.ctl.unlock()
        runCurrent()
        r.ctl.startPinEdit()
        r.link.pinRefusals += ApiException(403, "forbidden")
        r.type("135790")
        r.type("135790")
        runCurrent()
        assertEquals(PinEdit(change = true, stage = PinEditStage.CURRENT, error = LanPairing.SET_MEANWHILE), r.state.pinEdit)
        assertEquals(LanPairing.PinStatus.SET, r.state.pin)
    }

    @Test
    fun busyPinRetriesOnlyOnceAndOnlyWhileUnlocked() = runTest {
        val r = Rig(this)
        r.link.pairing = "locked"
        r.ctl.unlock()
        runCurrent()
        r.ctl.startPinEdit()
        repeat(3) { r.link.pinRefusals += ApiException(429, "rate_limited", retryAfterS = 1) }
        r.type("135790135790")
        runCurrent()
        assertTrue(r.state.pinEdit!!.busy)
        assertEquals(1, r.link.pins.size)
        advanceTimeBy(2_001)
        runCurrent()
        assertEquals(2, r.link.pins.size)
        assertEquals("Link is busy. Try again in a second.", r.state.pinEdit!!.error)
        r.type("135790135790")
        runCurrent()
        r.ctl.lock()
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(3, r.link.pins.size)
        assertNull(r.state.pinEdit)
    }

    @Test
    fun pinRefusalsAndLocking() = runTest {
        val r = Rig(this)
        r.link.pairing = "locked"
        r.ctl.unlock()
        runCurrent()
        r.ctl.startPinEdit()
        r.link.pinRefusals += ApiException(429, "rate_limited", retryAfterS = 900)
        r.type("135790")
        r.type("135790")
        runCurrent()
        assertEquals("Too many tries. Try again in 15 minutes.", r.state.pinEdit!!.error)
        assertEquals(PinEditStage.NEW, r.state.pinEdit!!.stage)
        // Locking (the app in the background) drops the page and a late answer.
        r.link.hold = CompletableDeferred()
        r.type("135790")
        r.type("135790")
        runCurrent()
        assertTrue(r.state.pinEdit!!.busy)
        r.ctl.lock()
        assertNull(r.state.pinEdit)
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertNull(r.state.pinEdit)
        assertFalse(r.state.pinSaved)
        // Back on New PIN closes the page; on Enter it again it goes back to New PIN.
        r.link.hold = null
        r.link.pairing = "locked"
        r.ctl.unlock()
        runCurrent()
        r.ctl.startPinEdit()
        r.type("135790")
        r.ctl.pinBack()
        assertEquals(PinEditStage.NEW, r.state.pinEdit!!.stage)
        r.ctl.pinBack()
        assertNull(r.state.pinEdit)
    }
}
