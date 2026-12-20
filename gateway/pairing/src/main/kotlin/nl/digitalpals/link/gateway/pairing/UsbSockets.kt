package nl.digitalpals.link.gateway.pairing

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import java.io.Closeable
import java.io.FileDescriptor
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException

/** Opens the listening socket for a [UsbBinding]. Tests use loopback sockets. */
fun interface UsbSockets {
    /** Listens on [binding]'s address and [port], on its interface only. Throws when it can't. */
    @Throws(IOException::class)
    fun listen(binding: UsbBinding, port: Int, backlog: Int): UsbServer
}

/** A listening socket. [close] may come from any thread and wakes a blocked [accept]. */
interface UsbServer : Closeable {
    /** The next connection. Throws once closed, or when accepting fails. */
    @Throws(IOException::class)
    fun accept(): UsbAccepted

    override fun close()
}

/** One accepted connection with both ends as the kernel gave them; null where it couldn't say. */
class UsbAccepted(val socket: Socket, val local: InetSocketAddress?, val peer: InetSocketAddress?)

/**
 * The listener's sockets on Android, through the kernel directly ([Os]).
 *
 * Link binds this whole process to home Wi-Fi (`bindProcessToNetwork`, LocalNetwork.kt) so that
 * calls stay on the home network, and every socket made afterwards carries Wi-Fi's network mark.
 * A plain `ServerSocket` on the USB address would then answer the box's connection through Wi-Fi's
 * routes, and the box would never hear back. Changing the process's binding would move Link's
 * calls, so this socket is bound to the USB interface itself instead (`SO_BINDTOIFINDEX`, which a
 * normal app may set once on a socket not yet bound to a device, Linux 5.7 and newer): the kernel
 * then takes connections only when they arrive on that interface (never Wi-Fi, mobile data or
 * loopback, even to this address) and sends every reply out of it, whatever the process is bound
 * to. Android's tethering keeps the USB network out of ConnectivityManager's networks (a local-only
 * downstream), so there is no `Network` to bind to. When the kernel refuses the interface binding,
 * nothing listens: [listen] throws [InterfaceBindingRefused].
 */
object AndroidUsbSockets : UsbSockets {
    /** `SO_BINDTOIFINDEX` (asm-generic socket.h, Linux 5.0): binds a socket to an interface by index. */
    private const val SO_BINDTOIFINDEX = 62
    /** A reply that can't be written within this ends the connection: a worker never waits on a stuck box. */
    private const val SEND_TIMEOUT_MS = 5_000L

    override fun listen(binding: UsbBinding, port: Int, backlog: Int): UsbServer {
        val fd = try {
            Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM or OsConstants.SOCK_CLOEXEC, 0)
        } catch (e: ErrnoException) {
            throw SocketException("socket failed").apply { initCause(e) }
        }
        try {
            Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, OsConstants.SO_REUSEADDR, 1)
            try {
                Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, SO_BINDTOIFINDEX, binding.index)
            } catch (e: ErrnoException) {
                throw InterfaceBindingRefused(e)
            }
            Os.bind(fd, binding.address, port)
            Os.listen(fd, backlog)
        } catch (e: Exception) {
            quietly { Os.close(fd) }
            if (e is IOException) throw e
            throw SocketException("listen failed").apply { initCause(e) }
        }
        return FdServer(fd)
    }

    /**
     * Errors Linux's accept passes on from a connection that went before it was taken (accept(2)):
     * the next connection is taken as usual.
     */
    private val GONE_BEFORE_ACCEPT = setOf(OsConstants.ECONNABORTED, OsConstants.EPROTO, OsConstants.ENETDOWN,
        OsConstants.ENONET, OsConstants.EHOSTUNREACH, OsConstants.ENETUNREACH, OsConstants.EOPNOTSUPP,
        OsConstants.ENOPROTOOPT, OsConstants.EAGAIN, OsConstants.EINTR)

    private class FdServer(fd: FileDescriptor) : UsbServer {
        private val handle = descriptor(fd)

        override fun accept(): UsbAccepted {
            val accepted = handle.use { fd ->
                var taken: FileDescriptor? = null
                var gone = 0
                while (taken == null) {
                    taken = try {
                        // The peer is read with getpeername below; this only gives libcore somewhere to write it.
                        Os.accept(fd, InetSocketAddress(0))
                    } catch (e: ErrnoException) {
                        // Never a busy loop: errors that keep coming end this socket, and the listener opens another.
                        if (e.errno !in GONE_BEFORE_ACCEPT || handle.closed || ++gone > 16) {
                            throw SocketException("accept failed").apply { initCause(e) }
                        }
                        null
                    }
                }
                taken
            }
            try {
                quietly { Os.fcntlInt(accepted, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC) }
                Os.setsockoptTimeval(accepted, OsConstants.SOL_SOCKET, OsConstants.SO_SNDTIMEO,
                    StructTimeval.fromMillis(SEND_TIMEOUT_MS))
                val local = Os.getsockname(accepted) as? InetSocketAddress
                val peer = Os.getpeername(accepted) as? InetSocketAddress
                return UsbAccepted(StreamSocket(FdStream(accepted), local, peer), local, peer)
            } catch (e: Exception) {
                quietly { Os.close(accepted) }
                if (e is IOException) throw e
                throw SocketException("accepted socket failed").apply { initCause(e) }
            }
        }

        override fun close() = handle.close()
    }

    /** An accepted connection's descriptor. */
    private class FdStream(fd: FileDescriptor) : RawStream {
        private val handle = descriptor(fd)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = handle.use { fd ->
            try {
                val n = Os.read(fd, buffer, offset, length)
                if (n == 0 && length > 0) -1 else n
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EAGAIN) throw SocketTimeoutException("read timed out")
                throw SocketException("read failed").apply { initCause(e) }
            }
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int): Int = handle.use { fd ->
            try {
                Os.write(fd, buffer, offset, length)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EAGAIN) throw SocketTimeoutException("write timed out")
                throw SocketException("write failed").apply { initCause(e) }
            }
        }

        override fun setReadTimeout(millis: Int) = handle.use { fd ->
            try {
                Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO, StructTimeval.fromMillis(millis.toLong()))
            } catch (e: ErrnoException) {
                throw SocketException("timeout failed").apply { initCause(e) }
            }
        }

        override fun setNoDelay(on: Boolean) = handle.use { fd ->
            try {
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, OsConstants.TCP_NODELAY, if (on) 1 else 0)
            } catch (e: ErrnoException) {
                throw SocketException("option failed").apply { initCause(e) }
            }
        }

        override fun shutdownOutput() = handle.use { fd ->
            try {
                Os.shutdown(fd, OsConstants.SHUT_WR)
            } catch (e: ErrnoException) {
                throw SocketException("shutdown failed").apply { initCause(e) }
            }
        }

        override fun close() = handle.close()
    }

    /** Shut down at once on close, which wakes a blocked accept or read; closed after the last call returns. */
    private fun descriptor(fd: FileDescriptor) = SharedHandle(fd,
        shutdown = { quietly { Os.shutdown(it, OsConstants.SHUT_RDWR) } },
        release = { quietly { Os.close(it) } })

    private inline fun quietly(block: () -> Unit) {
        try { block() } catch (_: Exception) {}
    }
}

/**
 * Something that several threads use and one closes, such as a socket's descriptor. [close] calls
 * [shutdown] at once, which wakes a thread blocked on it, and [release] runs once, when no [use]
 * runs any more: a descriptor's number is never reused under a running call.
 */
internal class SharedHandle<T>(
    private val value: T,
    private val shutdown: (T) -> Unit,
    private val release: (T) -> Unit,
) {
    private val lock = Any()
    private var users = 0
    private var released = false
    @Volatile var closed = false
        private set

    /** Runs [block] with the value; throws [SocketException] once closed. */
    fun <R> use(block: (T) -> R): R {
        synchronized(lock) {
            if (closed) throw SocketException("Socket is closed")
            users++
        }
        try {
            return block(value)
        } finally {
            val last = synchronized(lock) {
                users--
                (users == 0 && closed && !released).also { if (it) released = true }
            }
            if (last) release(value)
        }
    }

    /** From any thread, more than once. The shutdown counts as a use, so it never meets a released value. */
    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            users++
        }
        try {
            shutdown(value)
        } finally {
            val last = synchronized(lock) {
                users--
                (users == 0 && !released).also { if (it) released = true }
            }
            if (last) release(value)
        }
    }
}

/** The kernel refused to bind the socket to the USB interface: nothing listens rather than listening wider. */
class InterfaceBindingRefused(cause: Throwable) : SocketException("interface binding refused") {
    init { initCause(cause) }
}

/** What [StreamSocket] needs of a connected socket. Calls may come from several threads. */
internal interface RawStream {
    /** Reads up to [length] bytes, -1 at the end; throws [SocketTimeoutException] after the read timeout. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
    /** Writes some of [length] bytes and says how many. */
    fun write(buffer: ByteArray, offset: Int, length: Int): Int
    /** 0 waits for ever. */
    fun setReadTimeout(millis: Int)
    fun setNoDelay(on: Boolean)
    fun shutdownOutput()
    /** Ends the connection: wakes a blocked read or write. From any thread, more than once. */
    fun close()
}

/**
 * A connected [Socket] over a [RawStream], for [nl.digitalpals.link.gateway.whombat.WhombatEndpoint.serve].
 * It never opens a socket of its own: everything a connection doesn't support throws. [toString]
 * names no address.
 */
internal class StreamSocket(
    private val raw: RawStream,
    private val local: InetSocketAddress?,
    private val peer: InetSocketAddress?,
) : Socket() {
    private val lock = Any()
    @Volatile private var closed = false
    @Volatile private var outputShut = false
    @Volatile private var inputShut = false
    private var timeout = 0
    private var noDelay = false

    private val input = object : java.io.InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            while (true) {
                val n = read(one, 0, 1)
                if (n < 0) return -1
                if (n == 1) return one[0].toInt() and 0xff
            }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            open()
            if (inputShut) return -1
            return raw.read(b, off, len)
        }

        override fun close() = this@StreamSocket.close()
    }

    private val output = object : java.io.OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
            var at = off
            val end = off + len
            while (at < end) {
                open()
                if (outputShut) throw SocketException("Socket output is shutdown")
                val n = raw.write(b, at, end - at)
                if (n <= 0) throw SocketException("write failed")
                at += n
            }
        }

        override fun close() = this@StreamSocket.close()
    }

    private fun open() {
        if (closed) throw SocketException("Socket is closed")
    }

    override fun getInputStream(): java.io.InputStream {
        open()
        if (inputShut) throw SocketException("Socket input is shutdown")
        return input
    }

    override fun getOutputStream(): java.io.OutputStream {
        open()
        if (outputShut) throw SocketException("Socket output is shutdown")
        return output
    }

    override fun setSoTimeout(timeout: Int) {
        if (timeout < 0) throw IllegalArgumentException("timeout can't be negative")
        open()
        synchronized(lock) {
            raw.setReadTimeout(timeout)
            this.timeout = timeout
        }
    }

    override fun getSoTimeout(): Int {
        open()
        return synchronized(lock) { timeout }
    }

    override fun setTcpNoDelay(on: Boolean) {
        open()
        synchronized(lock) {
            raw.setNoDelay(on)
            noDelay = on
        }
    }

    override fun getTcpNoDelay(): Boolean {
        open()
        return synchronized(lock) { noDelay }
    }

    override fun shutdownOutput() {
        open()
        if (outputShut) throw SocketException("Socket output is already shutdown")
        raw.shutdownOutput()
        outputShut = true
    }

    override fun shutdownInput() {
        open()
        if (inputShut) throw SocketException("Socket input is already shutdown")
        inputShut = true
    }

    override fun close() {
        if (closed) return
        closed = true
        raw.close()
    }

    override fun isClosed() = closed
    override fun isConnected() = true
    override fun isBound() = true
    override fun isInputShutdown() = inputShut
    override fun isOutputShutdown() = outputShut

    override fun getInetAddress(): java.net.InetAddress? = peer?.address
    override fun getPort(): Int = peer?.port ?: 0
    override fun getLocalAddress(): java.net.InetAddress? = local?.address
    override fun getLocalPort(): Int = local?.port ?: -1
    override fun getRemoteSocketAddress(): java.net.SocketAddress? = peer
    override fun getLocalSocketAddress(): java.net.SocketAddress? = local
    override fun getChannel(): java.nio.channels.SocketChannel? = null

    override fun connect(endpoint: java.net.SocketAddress?) = unsupported()
    override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) = unsupported()
    override fun bind(bindpoint: java.net.SocketAddress?) = unsupported()
    override fun sendUrgentData(data: Int) = unsupported()
    override fun setSoLinger(on: Boolean, linger: Int) = unsupported()
    override fun getSoLinger(): Int = unsupported()
    override fun setOOBInline(on: Boolean) = unsupported()
    override fun getOOBInline(): Boolean = unsupported()
    override fun setSendBufferSize(size: Int) = unsupported()
    override fun getSendBufferSize(): Int = unsupported()
    override fun setReceiveBufferSize(size: Int) = unsupported()
    override fun getReceiveBufferSize(): Int = unsupported()
    override fun setKeepAlive(on: Boolean) = unsupported()
    override fun getKeepAlive(): Boolean = unsupported()
    override fun setTrafficClass(tc: Int) = unsupported()
    override fun getTrafficClass(): Int = unsupported()
    override fun setReuseAddress(on: Boolean) = unsupported()
    override fun getReuseAddress(): Boolean = unsupported()
    override fun <T : Any?> setOption(name: java.net.SocketOption<T>?, value: T): Socket = unsupported()
    override fun <T : Any?> getOption(name: java.net.SocketOption<T>?): T = unsupported()
    override fun supportedOptions(): Set<java.net.SocketOption<*>> = emptySet()
    override fun setPerformancePreferences(connectionTime: Int, latency: Int, bandwidth: Int) {}

    override fun toString() = "StreamSocket"

    private fun unsupported(): Nothing = throw SocketException("not supported on this connection")
}
