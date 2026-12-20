package nl.digitalpals.link.gateway.whombat

import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/*
 * The shared files in test resources whombat/ are Whombat's
 * appliance/network/linkgateway/peer/testdata/ files, copied unchanged: the bytes Whombat's Go
 * daemon and its Zod contract are tested against. Refresh them together with Whombat, never by
 * hand.
 */
internal object Fixtures {
    fun bytes(name: String): ByteArray = checkNotNull(javaClass.getResource("/whombat/$name")).readBytes()

    fun json(name: String): JsonObject = Json.parseToJsonElement(bytes(name).decodeToString()).jsonObject

    /** A message as compact JSON, its fields in the file's order. */
    fun raw(message: JsonElement): ByteArray = Json.encodeToString(JsonElement.serializer(), message).encodeToByteArray()
}

internal fun unhexAny(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

internal fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

/** A monotonic clock the test moves. */
internal class FakeClock(start: Long = 1_000_000L) {
    private val now = AtomicLong(start)
    fun now() = now.get()
    fun advance(ms: Long) = now.addAndGet(ms)
}

/** Random bytes from a script first (each chunk the size asked for), then from a fixed seed. */
internal class ScriptedRandom(vararg chunks: ByteArray) : SecureRandom() {
    private val script = ArrayDeque(chunks.toList())
    private val rest = java.util.Random(7)

    @Synchronized override fun nextBytes(bytes: ByteArray) {
        val next = script.removeFirstOrNull()
        if (next != null) {
            check(next.size == bytes.size)
            next.copyInto(bytes)
        } else {
            rest.nextBytes(bytes)
        }
    }
}

/** The Pixel of Whombat's `peertest.SampleReport`: made-up values of an idle, healthy Pixel. */
internal fun sampleReadings() = Readings(
    uptimeS = 86400,
    device = Device("Pixel 9 Pro XL", "17", "2026-12-05", SystemUpdate.UP_TO_DATE),
    gateway = GatewayInfo("0.19.0", GatewayUpdate.UP_TO_DATE, root = true),
    battery = Battery(79, Charge.PAUSED, Plugged.USB, 264, BatteryHealth.GOOD, 312, Care.ON, 80),
    memory = Memory(15872, 6210),
    storage = Storage(244140, 181003),
    radio = Radio(RadioService.IN, "Example Mobile", Rat.NR_NSA, 3, -98, -11, 9, roaming = false, mobileData = true),
    tether = Tether(TetherState.ON, Upstream.WIFI),
    link = LinkState(ServerState.CONNECTED, RouteState.READY, RouteState.READY, AudioState.READY, LineState.IDLE),
    switches = DeviceSwitches(SwitchState.APPLIED, SwitchState.APPLIED, SwitchState.OFF),
)

/** The Android side, as a test sets it up. */
internal class FakeService(@Volatile var pairing: PairingSecret?) : WhombatUsbService {
    @Volatile var readings: () -> Readings = ::sampleReadings
    @Volatile var idle = true
    @Volatile var decide: (Action) -> ActionStart = { ActionStart.Accept { } }
    val guards: MutableList<GuardState> = Collections.synchronizedList(mutableListOf())
    val events: MutableList<WhombatEvent> = Collections.synchronizedList(mutableListOf())
    val unpairs = AtomicInteger()
    val decided: MutableList<Action> = Collections.synchronizedList(mutableListOf())

    @Volatile var allowPairing = false
    override fun handoff(wrap: (ByteArray) -> ByteArray): ByteArray? {
        if (!allowPairing) return null
        return wrap(checkNotNull(pairing).export()).also { allowPairing = false }
    }
    override fun pairing() = pairing
    override fun readings() = readings.invoke()
    override fun lineIdle() = idle
    override fun action(action: Action): ActionStart {
        decided += action
        return decide(action)
    }
    override fun guardChanged(state: GuardState) {
        guards += state
    }
    override fun unpaired(authenticated: PairingSecret) {
        if (pairing != authenticated) return
        unpairs.incrementAndGet()
        pairing = null
    }
    override fun event(event: WhombatEvent) {
        events += event
    }
}

/** An HTTP answer: status and body. */
internal class Got(val status: Int, val body: ByteArray) {
    val error: PhoneError? get() = if (status == 200) null else Envelopes.readErrorReply(body).error
    val retryAfterS: Int? get() = Envelopes.readErrorReply(body).retryAfterS
}

/**
 * Whombat's daemon, as far as tests need it: the challenge, a fresh nonce, the sealed request and
 * the strict reading of the reply. [post] is the transport: the endpoint's handler, or HTTP.
 */
internal class Daemon(
    val secret: PairingSecret,
    private val post: (path: String, body: ByteArray) -> Got,
    private val random: java.util.Random = java.util.Random(11),
) {
    fun challenge(keyId: String = secret.keyId): Got = post(WhombatUsb.PATH_CHALLENGE, Envelopes.writeChallengeRequest(keyId))

    fun freshChallenge(): ByteArray {
        val got = challenge()
        check(got.status == 200) { "challenge: ${got.status}" }
        return Envelopes.readChallengeReply(got.body)
    }

    fun nonce() = ByteArray(16).also(random::nextBytes)

    /** One exchange; [box] makes the request box (it may tamper with it). */
    fun send(
        plain: ByteArray,
        challenge: ByteArray = freshChallenge(),
        nonce: ByteArray = nonce(),
        box: (Exchange, ByteArray) -> ByteArray = { ex, p -> secret.seal(Direction.TO_PHONE, ex, p) },
    ): Sent {
        val ex = Exchange(challenge, nonce)
        val body = Envelopes.writeExchangeRequest(secret.keyId, ex, box(ex, plain))
        return Sent(ex, body, post(WhombatUsb.PATH_EXCHANGE, body))
    }

    inner class Sent(val exchange: Exchange, val body: ByteArray, val got: Got) {
        /** The opened reply, read as the daemon reads it. */
        fun reply(op: RequestOp): Reply {
            check(got.status == 200) { "exchange: ${got.status} ${got.body.decodeToString()}" }
            val box = Envelopes.readExchangeReply(got.body)
            val plain = checkNotNull(secret.open(Direction.TO_DAEMON, exchange, box)) { "the reply didn't open" }
            return Reply.decode(plain, op)
        }

        fun again(): Got = post(WhombatUsb.PATH_EXCHANGE, body)
    }

    fun request(r: Request): Reply = send(r.encode()).reply(r.op)
    fun status(): Report = (request(Request.Status) as Reply.OfStatus).report
    fun guard(seconds: Int): GuardState = (request(Request.Guard(seconds)) as Reply.OfGuard).guard
    fun action(a: Action): ActionResult = (request(Request.RunAction(a)) as Reply.OfAction).result
}

/** A daemon that calls the endpoint's handler directly, running the after-reply work as serve does. */
internal fun direct(endpoint: WhombatEndpoint): (String, ByteArray) -> Got = { path, body ->
    val answer = endpoint.handle("POST", path, body)
    val got = Got(answer.status, checkNotNull(answer.body) { "no answer" })
    answer.after?.invoke()
    got
}
