package io.github.sparkcyf.voicesipagent.privileged

import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor

/** A helper as either path would hand it over: only its identity and call access matter here. */
internal class FakeHelper(private val helperUid: Int) : IPrivilegedService {
    var alive = true
    var closedAudio = 0
    var setups = 0
    var setupAnswer = CallAccessResult(appOp = true, companion = true, appOpChanged = true, companionAdded = true, dialerKept = true)
    override fun asBinder(): IBinder? = null
    override fun destroy() = Unit
    override fun getUid() = helperUid
    override fun openCallAudio(method: Int, sampleRate: Int): ParcelFileDescriptor = error("unused")
    override fun closeCallAudio() { closedAudio++ }
    override fun audioStats() = ""
    override fun setLocalOutputMuted(muted: Boolean) = ""
    override fun callAudioStatus(): Bundle = error("unused")
    override fun setDirectOutputMuteBlocked(blocked: Boolean) = Unit
    override fun voiceHealth(packageName: String): Bundle = error("unused")
    override fun injectedFrames() = -1L
    override fun setUpCallAccess(packageName: String): Bundle {
        setups++
        return setupAnswer.toBundle()
    }
    var simLockAnswer = SimLock.OFF
    var simLocks = 0
    override fun simLock(subscription: Int): Int {
        simLocks++
        return simLockAnswer
    }
    /** The charger's [stop, start] as the helper would read them; empty for missing nodes. */
    var levels = intArrayOf(100, 0)
    var levelReads = 0
    val levelWrites = mutableListOf<Pair<Int, Int>>()
    var writeTakes = true
    override fun chargeLevels(): IntArray {
        levelReads++
        return levels
    }
    override fun setChargeLevels(stop: Int, start: Int): Boolean {
        levelWrites += stop to start
        if (writeTakes) levels = intArrayOf(stop, start)
        return writeTakes
    }
    var reconnects = 0
    var reconnectAnswer = true
    /** Runs inside reconnectMobileNetwork, as the helper's cycle would, before it answers. */
    var duringReconnect: (() -> Unit)? = null
    override fun reconnectMobileNetwork(): Boolean {
        reconnects++
        duringReconnect?.invoke()
        return reconnectAnswer
    }
    var ends = 0
    /** What endMobileReconnect does: airplane mode off, by default. */
    var onEnd: () -> Boolean = { true }
    override fun endMobileReconnect(): Boolean {
        ends++
        return onEnd()
    }
}

/** su and libsu, driven by hand: background work and timers run only when a test says so. */
internal class FakeRootBackend : RootConnector.Backend {
    class Binding(val handle: Any, val connected: (Any, IPrivilegedService?) -> Unit, val disconnected: () -> Unit)

    var su = true
    var grantAnswer = true
    var grants = 0
    private val tasks = ArrayDeque<() -> Unit>()
    private val timers = mutableListOf<() -> Unit>()
    val binds = mutableListOf<Binding>()
    val unbinds = mutableListOf<Any>()

    override fun suPresent() = su
    override fun grant(): Boolean {
        grants++
        return grantAnswer
    }
    override fun async(task: () -> Unit) { tasks += task }
    override fun later(millis: Long, task: () -> Unit) {
        check(millis == RootConnector.BIND_TIMEOUT_MILLIS)
        timers += task
    }
    override fun bind(onConnected: (Any, IPrivilegedService?) -> Unit, onDisconnected: () -> Unit): Any {
        val handle = Any()
        binds += Binding(handle, onConnected, onDisconnected)
        return handle
    }
    override fun unbind(handle: Any) { unbinds += handle }
    override fun isAlive(service: IPrivilegedService) = (service as FakeHelper).alive

    /** su answers: the root manager's prompt was accepted or refused. */
    fun answer() { while (tasks.isNotEmpty()) tasks.removeFirst()() }
    fun timeOut() { val due = timers.toList(); timers.clear(); due.forEach { it() } }
    val pending get() = tasks.size
    fun connect(uid: Int = 0, binding: Binding = binds.last()) = FakeHelper(uid).also { binding.connected(binding.handle, it) }
    fun disconnect(binding: Binding = binds.last()) = binding.disconnected()
}

internal class FakeShizukuBackend : ShizukuConnector.Backend {
    var binderAlive = false
    var serverUid = 2000
    var granted = false
    var refused = false
    var bindCalls = 0
    var permissionRequests = 0
    var onBinderReceived: (() -> Unit)? = null
    val connections = mutableListOf<Pair<(IPrivilegedService?) -> Unit, () -> Unit>>()

    override fun pingBinder() = binderAlive
    override fun isPreV11() = false
    override fun version() = 13
    override fun uid() = serverUid
    override fun permissionGranted() = granted
    override fun permissionRefused() = refused
    override fun requestPermission(code: Int) { permissionRequests++ }
    override fun addListeners(
        onBinderReceived: () -> Unit,
        onBinderDead: () -> Unit,
        onPermissionResult: (code: Int, granted: Boolean) -> Unit,
    ) {
        this.onBinderReceived = onBinderReceived
        if (binderAlive) onBinderReceived()
    }
    override fun removeListeners() { onBinderReceived = null }
    override fun bind(onConnected: (IPrivilegedService?) -> Unit, onDisconnected: () -> Unit): Any {
        bindCalls++
        connections += onConnected to onDisconnected
        return Any()
    }
    override fun unbind(handle: Any, remove: Boolean) = Unit
    override fun isAlive(service: IPrivilegedService) = (service as FakeHelper).alive

    /** Shizuku running and Link Gateway allowed there. */
    fun running(uid: Int = 2000) {
        binderAlive = true
        granted = true
        serverUid = uid
    }
}
