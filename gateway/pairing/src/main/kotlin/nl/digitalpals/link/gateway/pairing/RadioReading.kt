package nl.digitalpals.link.gateway.pairing

import android.telephony.CellInfo
import android.telephony.ServiceState
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import nl.digitalpals.link.gateway.contract.MAX_LEVEL
import nl.digitalpals.link.gateway.contract.RSRP_RANGE
import nl.digitalpals.link.gateway.contract.RSRQ_RANGE
import nl.digitalpals.link.gateway.contract.Radio
import nl.digitalpals.link.gateway.contract.Rat
import nl.digitalpals.link.gateway.contract.SINR_RANGE
import nl.digitalpals.link.gateway.contract.Service

/** One cell's signal as Android gives it: RSRP, RSRQ and SINR, each [CellInfo.UNAVAILABLE] when unknown. */
internal class CellSignal(val rsrp: Int, val rsrq: Int, val sinr: Int)

/**
 * What Android said about the selected subscription in one sample, as plain numbers: its service
 * state, roaming, bars, data network kind (with the 5G override) and the voice network kind as a
 * fallback, and the 4G and 5G cells' signal. Never a cell identity, band, operator or location.
 * Null fields: Android gave no answer in time.
 */
internal class RadioReading(
    val state: Int?,
    val roaming: Boolean,
    val level: Int?,
    val networkType: Int = TelephonyManager.NETWORK_TYPE_UNKNOWN,
    val overrideType: Int = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE,
    val voiceType: Int = TelephonyManager.NETWORK_TYPE_UNKNOWN,
    val lte: CellSignal? = null,
    val nr: CellSignal? = null,
) {
    /** The contract's [Radio]: numbers out of range or for another network kind are left out. */
    fun radio(): Radio {
        val service = when (state) {
            ServiceState.STATE_IN_SERVICE -> Service.inService
            ServiceState.STATE_OUT_OF_SERVICE -> Service.out
            ServiceState.STATE_EMERGENCY_ONLY -> Service.emergency
            ServiceState.STATE_POWER_OFF -> Service.off
            else -> Service.unknown
        }
        val kind = rat(networkType).takeIf { it != Rat.unknown } ?: rat(voiceType)
        val rat = when {
            kind == Rat.lte && overrideType in NR_OVERRIDES -> Rat.nr_nsa
            kind == Rat.unknown && service != Service.inService -> Rat.none
            else -> kind
        }
        // 5G standalone reads the NR cell; 4G and 5G on a 4G anchor read the 4G cell, the NR one when there's none.
        val cell = when (rat) {
            Rat.nr -> nr
            Rat.lte -> lte
            Rat.nr_nsa -> lte ?: nr
            else -> null
        }
        return Radio(
            service = service,
            level = (level ?: 0).coerceIn(0, MAX_LEVEL),
            rat = rat,
            rsrp = cell?.rsrp?.takeIf { it in RSRP_RANGE },
            rsrq = cell?.rsrq?.takeIf { it in RSRQ_RANGE },
            sinr = cell?.sinr?.takeIf { it in SINR_RANGE },
            roaming = roaming,
        )
    }

    companion object {
        private val NR_OVERRIDES = setOf(
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA,
            @Suppress("DEPRECATION") TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA_MMWAVE,
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED,
        )

        /** Android's network type as the contract's kind. Wi-Fi calling (IWLAN) is no mobile network kind. */
        @Suppress("DEPRECATION")
        fun rat(type: Int): Rat = when (type) {
            TelephonyManager.NETWORK_TYPE_NR -> Rat.nr
            TelephonyManager.NETWORK_TYPE_LTE, 19 /* LTE_CA, hidden */ -> Rat.lte
            TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
            TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_TD_SCDMA,
            TelephonyManager.NETWORK_TYPE_EVDO_0, TelephonyManager.NETWORK_TYPE_EVDO_A, TelephonyManager.NETWORK_TYPE_EVDO_B,
            TelephonyManager.NETWORK_TYPE_EHRPD -> Rat.umts
            TelephonyManager.NETWORK_TYPE_GSM, TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE,
            TelephonyManager.NETWORK_TYPE_CDMA, TelephonyManager.NETWORK_TYPE_1xRTT, TelephonyManager.NETWORK_TYPE_IDEN -> Rat.gsm
            else -> Rat.unknown
        }
    }
}
