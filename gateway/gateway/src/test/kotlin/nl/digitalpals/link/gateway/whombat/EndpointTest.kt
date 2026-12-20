package nl.digitalpals.link.gateway.whombat

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Pixel's rules, through the endpoint's handler: challenges, boxes, limits, the guard, actions, unpair. */
class EndpointTest {
    private val pairing = PairingSecret.generate()
    private val clock = FakeClock()
    private val service = FakeService(pairing)
    private val endpoint = WhombatEndpoint(service, clock::now, ScriptedRandom(), HttpLimits())
    private val post = direct(endpoint)
    private val daemon = Daemon(pairing, post)
    private val status = Request.Status.encode()

    @Test fun aStatusReadsTheReport() {
        val report = daemon.status()
        assertEquals(Report(sampleReadings(), GuardState.RELEASED, null), report)
        assertTrue(WhombatEvent.EXCHANGE in service.events)
    }

    @Test fun aChallengeWorksOnceWhetherTheBoxOpensOrNot() {
        val sent = daemon.send(status)
        sent.reply(RequestOp.STATUS)
        assertEquals(PhoneError.STALE_CHALLENGE, sent.again().error)

        val challenge = daemon.freshChallenge()
        val tampered = daemon.send(status, challenge, box = { ex, p ->
            pairing.seal(Direction.TO_PHONE, ex, p).also { it[3] = (it[3].toInt() xor 1).toByte() }
        })
        assertEquals(PhoneError.BAD_BOX, tampered.got.error)
        // The same challenge, now with a good box: it was used up by the bad one.
        assertEquals(PhoneError.STALE_CHALLENGE, daemon.send(status, challenge).got.error)
        // A challenge nobody gave out.
        assertEquals(PhoneError.STALE_CHALLENGE, daemon.send(status, ByteArray(16)).got.error)
    }

    @Test fun aBoxOpensOnlyForItsOwnKeyExchangeAndDirection() {
        val other = PairingSecret.generate()
        // Another pairing's key id: unknown_key, and no challenge for it.
        assertEquals(PhoneError.UNKNOWN_KEY, daemon.challenge(other.keyId).error)
        // This key id, another secret's box.
        assertEquals(PhoneError.BAD_BOX, daemon.send(status, box = { ex, p -> other.seal(Direction.TO_PHONE, ex, p) }).got.error)
        // A reply-direction box sent as a request.
        assertEquals(PhoneError.BAD_BOX, daemon.send(status, box = { ex, p -> pairing.seal(Direction.TO_DAEMON, ex, p) }).got.error)
        // A box for another nonce.
        assertEquals(PhoneError.BAD_BOX, daemon.send(status, box = { ex, p -> pairing.seal(Direction.TO_PHONE, Exchange(ex.challenge, ByteArray(16)), p) }).got.error)
        // An earlier exchange's box under a fresh challenge.
        val first = daemon.send(status)
        val replayed = daemon.send(status, box = { _, _ -> Envelopes.readExchangeRequest(first.body).box })
        assertEquals(PhoneError.BAD_BOX, replayed.got.error)
        // The reply opens only for the daemon, in this exchange.
        val box = Envelopes.readExchangeReply(first.got.body)
        assertNull(pairing.open(Direction.TO_PHONE, first.exchange, box))
        assertNull(pairing.open(Direction.TO_DAEMON, Exchange(first.exchange.challenge, ByteArray(16)), box))
    }

    @Test fun aChallengeLastsThirtySecondsAndOnlyEightAreKept() {
        val old = daemon.freshChallenge()
        clock.advance(WhombatUsb.CHALLENGE_LIFE_MS)
        daemon.send(status, old).reply(RequestOp.STATUS)
        val older = daemon.freshChallenge()
        clock.advance(WhombatUsb.CHALLENGE_LIFE_MS + 1)
        assertEquals(PhoneError.STALE_CHALLENGE, daemon.send(status, older).got.error)

        val nine = List(9) { daemon.freshChallenge() }
        assertEquals(PhoneError.STALE_CHALLENGE, daemon.send(status, nine[0]).got.error)
        for (c in nine.drop(1)) daemon.send(status, c).reply(RequestOp.STATUS)
    }

    @Test fun overTwentyChallengesInTenSecondsSlowDown() {
        repeat(WhombatUsb.CHALLENGE_BURST) {
            assertEquals(200, daemon.challenge().status)
            clock.advance(100)
        }
        val refused = daemon.challenge()
        assertEquals(PhoneError.SLOW_DOWN, refused.error)
        assertEquals(429, refused.status)
        // The first of the twenty leaves the window 10 s after it came: 8 s from now.
        assertEquals(8, refused.retryAfterS)
        clock.advance(8_000)
        assertEquals(200, daemon.challenge().status)
    }

    @Test fun fiveBadBoxesInARowPauseEveryRequestForAMinute() {
        fun bad() = daemon.send(status, box = { ex, p -> PairingSecret.generate().seal(Direction.TO_PHONE, ex, p) }).got.error
        repeat(4) { assertEquals(PhoneError.BAD_BOX, bad()) }
        daemon.status() // A box that opens resets the count.
        repeat(4) { assertEquals(PhoneError.BAD_BOX, bad()) }
        val challenge = daemon.freshChallenge()
        assertEquals(PhoneError.BAD_BOX, bad())
        assertTrue(WhombatEvent.PAUSED in service.events)
        val paused = daemon.challenge()
        assertEquals(PhoneError.SLOW_DOWN, paused.error)
        assertEquals(60, paused.retryAfterS)
        assertEquals(PhoneError.SLOW_DOWN, daemon.send(status, challenge).got.error)
        clock.advance(59_500)
        assertEquals(1, daemon.challenge().retryAfterS)
        clock.advance(500)
        daemon.status()
    }

    @Test fun refusalsInThePlain() {
        fun error(path: String, text: String) = post(path, text.encodeToByteArray()).error
        val c = WhombatUsb.PATH_CHALLENGE
        assertEquals(PhoneError.UNSUPPORTED_VERSION, error(c, """{"v":2,"key_id":"${pairing.keyId}"}"""))
        assertEquals(PhoneError.UNSUPPORTED_VERSION, error(c, """{"v":2,"anything":["new",null,1.5]}"""))
        assertEquals(PhoneError.BAD_REQUEST, error(c, """{"v":"1","key_id":"${pairing.keyId}"}"""))
        assertEquals(PhoneError.BAD_REQUEST, error(c, """{"key_id":"${pairing.keyId}"}"""))
        assertEquals(PhoneError.BAD_REQUEST, error(c, """{"v":1,"key_id":"${pairing.keyId.uppercase()}"}"""))
        assertEquals(PhoneError.BAD_REQUEST, error(c, """{"v":1,"key_id":"${pairing.keyId}","extra":1}"""))
        assertEquals(PhoneError.BAD_REQUEST, error(c, """{"v":1,"Key_id":"${pairing.keyId}"}"""))
        assertEquals(PhoneError.BAD_REQUEST, error(c, "not json"))
        assertEquals(PhoneError.BAD_REQUEST, error("/whombat/v1/other", "{}"))
        assertEquals(PhoneError.BAD_REQUEST, endpoint.handle("GET", c, ByteArray(0)).let { Got(it.status, it.body!!) }.error)
        val big = """{"v":1,"key_id":"${pairing.keyId}"}""" + " ".repeat(WhombatUsb.MAX_CHALLENGE_REQUEST)
        assertEquals(PhoneError.BAD_REQUEST, error(c, big))
        // A box over the request limit, in canonical base64.
        val tooBig = Envelopes.writeExchangeRequest(pairing.keyId, Exchange(daemon.freshChallenge(), daemon.nonce()), ByteArray(WhombatUsb.MAX_REQUEST_PLAIN + 17))
        assertEquals(PhoneError.BAD_REQUEST, post(WhombatUsb.PATH_EXCHANGE, tooBig).error)

        service.pairing = null
        assertEquals(PhoneError.NOT_ENABLED, daemon.challenge().error)
        // Every refusal is the plain error shape, small, and names no value.
        val body = post(c, Envelopes.writeChallengeRequest(pairing.keyId)).body
        assertEquals("""{"v":1,"error":"not_enabled"}""", body.decodeToString())
        assertTrue(body.size <= WhombatUsb.MAX_ERROR_REPLY)
    }

    @Test fun sealedRefusalsForRequestsThatOpenButDontRead() {
        fun sealed(text: String) = (daemon.send(text.encodeToByteArray()).reply(RequestOp.STATUS) as Reply.Refused).error
        assertEquals(SealedError.UNSUPPORTED_OP, sealed("""{"op":"forget"}"""))
        assertEquals(SealedError.UNSUPPORTED_OP, sealed("""{"op":"shell","command":"reboot"}"""))
        assertEquals(SealedError.BAD_REQUEST, sealed("""{"op":"status","hold_s":5}"""))
        assertEquals(SealedError.BAD_REQUEST, sealed("""{"op":"guard","hold_s":901}"""))
        assertEquals(SealedError.BAD_REQUEST, sealed("""{"op":"guard","hold_s":1.5}"""))
        assertEquals(SealedError.BAD_REQUEST, sealed("""{"op":"action","action":{"action":"factory_reset"}}"""))
        assertEquals(SealedError.BAD_REQUEST, sealed("""{"op":"action","action":{"action":"charge_limit","care":true,"limit_percent":82}}"""))
        assertEquals(SealedError.BAD_REQUEST, sealed("""{"op":"action","action":{"action":"phone_reboot","silent":true}}"""))
        assertEquals(SealedError.BAD_REQUEST, sealed("""{"op":5}"""))
        assertEquals(SealedError.BAD_REQUEST, sealed("not json"))
        assertTrue(service.decided.isEmpty())
    }

    @Test fun firstExchangeAfterProcessRestartKeepsAnExistingHold() {
        val shared = FailoverGuard(clock::now)
        shared.hold(180)
        val again = WhombatEndpoint(service, clock::now, guard = shared)
        val box = Daemon(pairing, direct(again))
        assertTrue(box.status().guard.held)
        box.guard(0)
        assertFalse(shared.held())
    }

    @Test fun theGuardCountsByTheMonotonicClockAndEachHoldCountsFromNow() {
        assertEquals(GuardState(true, 180), daemon.guard(180))
        assertEquals(listOf(GuardState(true, 180)), service.guards)
        clock.advance(59_001)
        assertEquals(GuardState(true, 121), daemon.status().guard)
        // The renewal every 60 s moves the end.
        assertEquals(GuardState(true, 180), daemon.guard(180))
        clock.advance(179_999)
        assertTrue(endpoint.guard.held())
        assertEquals(1L, endpoint.guard.remainingMs())
        clock.advance(1)
        assertFalse(endpoint.guard.held())
        assertEquals(GuardState.RELEASED, daemon.status().guard)
        assertEquals(GuardState(true, 900), daemon.guard(900))
        // A shorter hold counts from now too; 0 releases.
        assertEquals(GuardState(true, 30), daemon.guard(30))
        assertEquals(GuardState.RELEASED, daemon.guard(0))
        assertEquals(0L, endpoint.guard.remainingMs())
    }

    @Test fun actionsAreIdleOnlyAndTheGuardHoldsBackWhatCutsMobileData() {
        service.idle = false
        assertEquals(ActionResult(ActionOutcome.BUSY_CALL), daemon.action(Action.UpdateCheck))
        service.idle = true
        daemon.guard(180)
        for (a in listOf(Action.PhoneReboot, Action.MobileReconnect, Action.TetherRepair)) {
            assertEquals(ActionResult(ActionOutcome.BUSY_GUARD), daemon.action(a))
        }
        assertTrue(service.decided.isEmpty())
        val ran = AtomicReference<ActionCompletion>()
        service.decide = { ActionStart.Accept(ran::set) }
        val accepted = daemon.action(Action.ChargeLimit(true, 85))
        assertEquals(ActionOutcome.ACCEPTED, accepted.outcome)
        assertEquals(listOf<Action>(Action.ChargeLimit(true, 85)), service.decided)
        val running = daemon.status().lastAction!!
        assertEquals(LastAction(accepted.id!!, ActionKind.CHARGE_LIMIT, ActionState.RUNNING, null, 0), running)
        // One at a time.
        assertEquals(ActionResult(ActionOutcome.BUSY_ACTION), daemon.action(Action.GatewayRestart))
        clock.advance(4_000)
        ran.get().finish(ActionEnd.DONE)
        ran.get().finish(ActionEnd.FAILED)
        assertEquals(LastAction(accepted.id, ActionKind.CHARGE_LIMIT, ActionState.DONE, ActionEnd.DONE, 4), daemon.status().lastAction)
        daemon.guard(0)
        val reboot = daemon.action(Action.PhoneReboot)
        assertEquals(ActionOutcome.ACCEPTED, reboot.outcome)
        assertNotEquals(accepted.id, reboot.id)
    }

    @Test fun theAndroidSideDecidesItsOwnRules() {
        for (outcome in ActionOutcome.entries - ActionOutcome.ACCEPTED) {
            service.decide = { ActionStart.Refuse(outcome) }
            assertEquals(ActionResult(outcome), daemon.action(Action.UpdateCheck))
        }
        service.decide = { throw IllegalStateException("broken") }
        assertEquals(ActionResult(ActionOutcome.FAILED), daemon.action(Action.UpdateCheck))
        assertNull(daemon.status().lastAction)

        // The work runs after the reply; a throw there ends the action as failed.
        service.decide = { ActionStart.Accept { throw IllegalStateException("broken") } }
        val ok = daemon.action(Action.Switches(silent = true))
        assertEquals(ActionOutcome.ACCEPTED, ok.outcome)
        assertEquals(LastAction(ok.id!!, ActionKind.SWITCHES, ActionState.FAILED, ActionEnd.FAILED, 0), daemon.status().lastAction)
    }

    @Test fun anActionEndsTheWayItSays() {
        val ran = AtomicReference<ActionCompletion>()
        service.decide = { ActionStart.Accept(ran::set) }
        val check = daemon.action(Action.UpdateCheck)
        ran.get().finish(ActionEnd.UPDATE_WAITING)
        assertEquals(LastAction(check.id!!, ActionKind.UPDATE_CHECK, ActionState.DONE, ActionEnd.UPDATE_WAITING, 0), endpoint.lastAction())
        // An update end for another action is a failure, never an invalid report.
        val restart = daemon.action(Action.GatewayRestart)
        ran.get().finish(ActionEnd.UP_TO_DATE)
        assertEquals(LastAction(restart.id!!, ActionKind.GATEWAY_RESTART, ActionState.FAILED, ActionEnd.FAILED, 0), daemon.status().lastAction)
        // An action that never says how it ended stops blocking after 15 minutes.
        val lost = daemon.action(Action.UpdateCheck)
        clock.advance(ActionLedger.RUNNING_LIMIT_MS)
        assertEquals(ActionResult(ActionOutcome.BUSY_ACTION), daemon.action(Action.GatewayRestart))
        clock.advance(1)
        assertEquals(ActionState.FAILED, daemon.status().lastAction!!.state)
        val late = ran.get()
        assertEquals(ActionOutcome.ACCEPTED, daemon.action(Action.GatewayRestart).outcome)
        late.finish(ActionEnd.DONE)
        assertEquals(ActionState.RUNNING, endpoint.lastAction()!!.state)
        assertNotEquals(lost.id, endpoint.lastAction()!!.id)
    }

    @Test fun unpairForgetsAfterTheReplyAndRefusesTheOldKeyAtOnce() {
        daemon.guard(180)
        val spare = daemon.freshChallenge()
        // The Android side hasn't forgotten yet when the box tries again.
        val ex = Exchange(daemon.freshChallenge(), daemon.nonce())
        val answer = endpoint.handle("POST", WhombatUsb.PATH_EXCHANGE,
            Envelopes.writeExchangeRequest(pairing.keyId, ex, pairing.seal(Direction.TO_PHONE, ex, Request.Unpair.encode())))
        assertEquals(200, answer.status)
        assertEquals(0, service.unpairs.get())
        assertFalse(endpoint.guard.held())
        assertEquals(PhoneError.NOT_ENABLED, daemon.challenge().error)
        assertEquals(PhoneError.NOT_ENABLED, daemon.send(status, spare).got.error)
        answer.after!!.invoke()
        assertEquals(1, service.unpairs.get())
        assertTrue(WhombatEvent.UNPAIRED in service.events)
        // A new code on the Pixel is a new pairing.
        val next = PairingSecret.generate()
        service.pairing = next
        Daemon(next, post).status()
        assertEquals(PhoneError.UNKNOWN_KEY, daemon.challenge().error)
    }

    @Test fun rotatingTheCodeCancelsAnActionStillWaitingForItsReply() {
        var ran = false
        service.decide = { ActionStart.Accept { ran = true } }
        val ex = Exchange(daemon.freshChallenge(), daemon.nonce())
        val action = Request.RunAction(Action.GatewayRestart).encode()
        val answer = endpoint.handle("POST", WhombatUsb.PATH_EXCHANGE,
            Envelopes.writeExchangeRequest(pairing.keyId, ex, pairing.seal(Direction.TO_PHONE, ex, action)))
        assertEquals(200, answer.status)
        service.pairing = PairingSecret.generate()
        endpoint.reset()
        answer.after!!.invoke()
        assertFalse(ran)
        assertEquals(ActionEnd.FAILED, endpoint.lastAction()?.outcome)
    }

    @Test fun delayedUnpairCannotEraseAReplacementCode() {
        val ex = Exchange(daemon.freshChallenge(), daemon.nonce())
        val answer = endpoint.handle("POST", WhombatUsb.PATH_EXCHANGE,
            Envelopes.writeExchangeRequest(pairing.keyId, ex, pairing.seal(Direction.TO_PHONE, ex, Request.Unpair.encode())))
        val next = PairingSecret.generate()
        service.pairing = next
        endpoint.reset()
        answer.after!!.invoke()
        assertEquals(next, service.pairing)
        Daemon(next, post).status()
    }

    @Test fun theUnpairReplyIsDone() {
        assertEquals(Reply.OfUnpair, daemon.request(Request.Unpair))
        assertEquals(1, service.unpairs.get())
        assertEquals(PhoneError.NOT_ENABLED, daemon.challenge().error)
    }

    @Test fun aNewPairingOrResetStartsAfresh() {
        daemon.guard(180)
        val open = daemon.freshChallenge()
        val next = PairingSecret.generate()
        service.pairing = next
        val nextDaemon = Daemon(next, post)
        nextDaemon.freshChallenge()
        assertFalse(endpoint.guard.held())
        assertEquals(PhoneError.UNKNOWN_KEY, daemon.send(status, open).got.error)
        nextDaemon.guard(180)
        val pending = nextDaemon.freshChallenge()
        endpoint.reset()
        assertFalse(endpoint.guard.held())
        assertEquals(PhoneError.STALE_CHALLENGE, nextDaemon.send(status, pending).got.error)
        // Off: refused, the guard dropped.
        nextDaemon.guard(180)
        service.pairing = null
        assertEquals(PhoneError.NOT_ENABLED, nextDaemon.challenge().error)
        assertFalse(endpoint.guard.held())
    }

    @Test fun aReadingThatFailsLeavesTheRequestUnanswered() {
        service.readings = { throw IllegalStateException("no battery") }
        val challenge = daemon.freshChallenge()
        val ex = Exchange(challenge, daemon.nonce())
        val answer = endpoint.handle("POST", WhombatUsb.PATH_EXCHANGE,
            Envelopes.writeExchangeRequest(pairing.keyId, ex, pairing.seal(Direction.TO_PHONE, ex, status)))
        assertNull(answer.body)
        service.readings = ::sampleReadings
        daemon.status()
    }

    @Test fun eventsAndRepliesCarryNoSecret() {
        daemon.status()
        daemon.guard(10)
        daemon.challenge(PairingSecret.generate().keyId)
        val code = hex(pairing.export())
        assertFalse(service.events.toString().contains(code))
        assertFalse(service.events.toString().contains(pairing.keyId))
        assertFalse(endpoint.guard.toString().contains(code))
        val sent = daemon.send(status)
        assertFalse(sent.got.body.decodeToString().contains(code))
        assertFalse(sent.got.body.decodeToString().contains("Pixel"))
    }

    @Test fun manyExchangesAtOnceKeepEveryRule() {
        val threads = 8
        val rounds = 60
        // All threads go at once each round; the clock moves 5 s between rounds, so no challenge
        // grows old in flight and no ten seconds see more than twenty.
        val barrier = CyclicBarrier(threads) { clock.advance(5_000) }
        val accepted = AtomicInteger()
        val running = AtomicInteger()
        val overlap = AtomicInteger()
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val release = CountDownLatch(1)
        service.decide = {
            ActionStart.Accept { done ->
                if (running.incrementAndGet() > 1) overlap.incrementAndGet()
                Thread {
                    release.await(5, TimeUnit.SECONDS)
                    running.decrementAndGet()
                    done.finish(ActionEnd.DONE)
                }.start()
            }
        }
        val pool = Executors.newFixedThreadPool(threads)
        repeat(threads) { t ->
            pool.execute {
                val d = Daemon(pairing, post, java.util.Random(t.toLong()))
                repeat(rounds) { i ->
                    try {
                        when ((i + t) % 4) {
                            0 -> d.status()
                            1 -> d.guard(i % 3 * 60)
                            2 -> if (d.action(Action.UpdateCheck).outcome == ActionOutcome.ACCEPTED) accepted.incrementAndGet()
                            else -> {
                                // A replay of a used exchange is always stale.
                                val sent = d.send(status)
                                sent.reply(RequestOp.STATUS)
                                check(sent.again().error == PhoneError.STALE_CHALLENGE)
                            }
                        }
                    } catch (e: Throwable) {
                        failures += e
                    }
                    barrier.await(10, TimeUnit.SECONDS)
                }
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
        release.countDown()
        assertEquals(emptyList<Throwable>(), failures)
        assertEquals(1, accepted.get())
        assertEquals(0, overlap.get())
    }

    @Test fun theDaemonsRequestsAreTheBytesWhombatSends() {
        // What Whombat's Go client marshals for each request, so the daemon's bytes and these agree.
        assertArrayEquals("""{"op":"status"}""".encodeToByteArray(), Request.Status.encode())
        assertArrayEquals("""{"op":"guard","hold_s":0}""".encodeToByteArray(), Request.Guard(0).encode())
        assertArrayEquals(
            """{"op":"action","action":{"action":"switches","silent":false,"mute_media":true}}""".encodeToByteArray(),
            Request.RunAction(Action.Switches(silent = false, muteMedia = true)).encode(),
        )
        assertArrayEquals("""{"op":"unpair"}""".encodeToByteArray(), Request.Unpair.encode())
    }
}
