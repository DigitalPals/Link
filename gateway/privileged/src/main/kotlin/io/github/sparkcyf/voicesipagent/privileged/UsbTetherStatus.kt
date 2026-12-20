package io.github.sparkcyf.voicesipagent.privileged

import android.os.Bundle

/**
 * USB tethering as the root service read it from Android's tethering service
 * ([IUsbTetherService.tetherStatus]): whether a USB interface is tethered, its name, this Pixel's own
 * private IPv4 address on it and the transport the tethering service uses upstream. Never a client's
 * address, a hardware address or a network's name.
 */
data class UsbTetherStatus(
    /** The tethering service answered in time. When false, nothing else here is known. */
    val read: Boolean,
    /** An interface of USB type is tethered. */
    val tethered: Boolean = false,
    /** The tethered USB interface, such as `ncm0`. */
    val iface: String? = null,
    /** This Pixel's private IPv4 address on it with the prefix length, such as `192.168.42.129/24`. */
    val address: String? = null,
    /** One of the `UPSTREAM_` codes. */
    val upstream: Int = UPSTREAM_UNKNOWN,
) {
    fun toBundle() = Bundle().apply {
        putBoolean(READ, read)
        putBoolean(TETHERED, tethered)
        putString(IFACE, iface)
        putString(ADDRESS, address)
        putInt(UPSTREAM, upstream)
    }

    companion object {
        /**
         * TetheringManager.TETHERING_USB. A @SystemApi constant that the public SDK leaves out; Android 17's
         * value (packages/modules/Connectivity, TetheringManager.java). On a Pixel that tethers over NCM,
         * Android still reports the interface with this type.
         */
        const val TETHERING_USB = 1

        /** Android's TETHER_ERROR_NO_ERROR, public in the SDK as TetheringManager.TETHER_ERROR_NO_ERROR. */
        const val OK = 0

        /** The tethering service didn't answer a start or a stop in time. */
        const val NO_ANSWER = -1

        /** No tethering service here: Android before 16, or the manager is missing. */
        const val UNAVAILABLE = -2

        const val UPSTREAM_UNKNOWN = 0
        /** Tethering has no upstream: whatever is connected gets no internet through this Pixel. */
        const val UPSTREAM_NONE = 1
        const val UPSTREAM_CELLULAR = 2
        const val UPSTREAM_WIFI = 3

        private const val READ = "read"
        private const val TETHERED = "tethered"
        private const val IFACE = "iface"
        private const val ADDRESS = "address"
        private const val UPSTREAM = "upstream"

        /** Interface names as Linux allows them: at most 15 characters (IFNAMSIZ), no spaces or slashes. */
        private val NAME = Regex("[A-Za-z0-9_.-]{1,15}")

        /** [name] when it could be an interface name, else null. */
        fun ifaceName(name: String?): String? = name?.takeIf(NAME::matches)

        /**
         * The USB interface among the tethered ones, given as (tethering type, name), or null. A Wi-Fi
         * hotspot, Bluetooth, Ethernet or a local-only NCM interface never counts.
         */
        fun usbIface(tethered: Collection<Pair<Int, String?>>): String? =
            tethered.firstNotNullOfOrNull { (type, name) -> if (type == TETHERING_USB) ifaceName(name) else null }

        /**
         * The upstream's transport, from that network's own capabilities: cellular or Wi-Fi only when it
         * is that one and not the other; unknown when unreadable or anything else. Never from the SIM's
         * signal: a strong signal doesn't mean tethering uses the mobile network.
         */
        fun upstream(cellular: Boolean?, wifi: Boolean?): Int = when {
            cellular == null || wifi == null -> UPSTREAM_UNKNOWN
            cellular && !wifi -> UPSTREAM_CELLULAR
            wifi && !cellular -> UPSTREAM_WIFI
            else -> UPSTREAM_UNKNOWN
        }

        /**
         * `a.b.c.d/n` for a private (RFC 1918) IPv4 address with a usable prefix, else null: never a
         * public, loopback, link-local or IPv6 address. Android's tethering picks its downstream subnets
         * from these ranges, so anything else is not its USB network.
         */
        fun privateIpv4(address: ByteArray?, prefix: Int): String? {
            if (address == null || address.size != 4 || prefix !in 8..30) return null
            val a = address.map { it.toInt() and 0xff }
            val private = a[0] == 10 || a[0] == 172 && a[1] in 16..31 || a[0] == 192 && a[1] == 168
            return if (private) "${a[0]}.${a[1]}.${a[2]}.${a[3]}/$prefix" else null
        }

        fun fromBundle(bundle: Bundle?): UsbTetherStatus {
            if (bundle == null || !bundle.getBoolean(READ)) return UsbTetherStatus(read = false)
            val upstream = bundle.getInt(UPSTREAM, UPSTREAM_UNKNOWN)
                .takeIf { it in UPSTREAM_UNKNOWN..UPSTREAM_WIFI } ?: UPSTREAM_UNKNOWN
            val iface = ifaceName(bundle.getString(IFACE))
            // Checked again on this side of the Binder: only an address this class would have written.
            val address = bundle.getString(ADDRESS)?.takeIf { it.matches(ADDRESS_TEXT) }
            val tethered = bundle.getBoolean(TETHERED) && iface != null
            return UsbTetherStatus(true, tethered, iface.takeIf { tethered }, address.takeIf { tethered }, upstream)
        }

        private val ADDRESS_TEXT = Regex("""(10|172|192)\.\d{1,3}\.\d{1,3}\.\d{1,3}/\d{1,2}""")
    }
}
