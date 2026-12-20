package nl.digitalpals.link.gateway.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Both directions are negotiated. Only these three choices cross the network. */
const val MANAGEMENT = "management"

private val revisionFormat = Regex("[0-9a-f]{16}")

@Serializable
data class Management(
    val revision: String,
    val silent: Boolean,
    val screen: Boolean,
    val media: Boolean,
    val reapply: Boolean = false,
) {
    init { require(revisionFormat.matches(revision)) }
}

@Serializable enum class SettingState { off, applied, pending, changed, unavailable }
@Serializable enum class Panel { on, off, doze, unknown }
@Serializable enum class PowerState { ok, hot, unplugged, draining, unknown }

/** Only fixed states and bounded counters. Never include a setting key or the local backup. */
@Serializable
data class ManagementReport(
    val revision: String,
    val silent: SettingState,
    val screen: SettingState,
    val media: SettingState,
    val consent: Boolean,
    val root: Boolean,
    val unlocked: Boolean,
    val spam: Boolean,
    val standby: Boolean,
    val display: Panel,
    @SerialName("screen_on_s") val screenOnSeconds: Int,
    val wakes: Int,
    val power: PowerState,
    @SerialName("temp_deci_c") val temperature: Int? = null,
) {
    init {
        require(revisionFormat.matches(revision) && screenOnSeconds >= 0 && wakes >= 0)
        require(temperature == null || temperature in -500..1000)
    }
}
