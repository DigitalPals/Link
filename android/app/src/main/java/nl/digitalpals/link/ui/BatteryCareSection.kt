package nl.digitalpals.link.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.api.BatteryCarePatch
import nl.digitalpals.link.domain.BatteryCareRules
import nl.digitalpals.link.store.SettingsState
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

/**
 * Link › Link Gateway's Battery care (docs/server-settings.md, section B): the “Limit
 * charging” switch, the level (60 to 95 in steps of 5) and one line on why. Stored on Link
 * for the Pixel, like quiet hours; nothing shows when Link sends no `battery_care`.
 */
@Composable
fun BatteryCareSection(state: SettingsState, onChange: (BatteryCarePatch) -> Unit) {
    val care = state.shownCare ?: return
    val ios = LinkTheme.ios
    val enabled = state.canChangeCare
    GroupLabel(BatteryCareRules.TITLE, aside = "Saved on Link")
    SegGroup {
        row { shape ->
            SegSwitch(
                title = BatteryCareRules.SWITCH,
                checked = care.enabled,
                onChange = { onChange(BatteryCarePatch(enabled = it)) },
                shape = shape,
                subtitle = BatteryCareRules.switchLine(care),
                icon = Icons.Filled.BatteryChargingFull,
                iconTint = ios.teal,
                enabled = enabled,
                pending = state.sendingCare?.enabled != null,
                dimWhenOff = state.sendingCare == null,
            )
        }
        row { shape ->
            var open by remember { mutableStateOf(false) }
            val levelOn = enabled && care.enabled
            Box {
                SegItem(
                    title = BatteryCareRules.LEVEL,
                    shape = shape,
                    icon = Icons.Filled.Tune,
                    iconTint = ios.teal,
                    onClick = if (levelOn) ({ open = true }) else null,
                    onClickLabel = "Change the level",
                    modifier = Modifier
                        .alpha(if (care.enabled) 1f else 0.38f)
                        .semantics { stateDescription = BatteryCareRules.percent(care.limitPercent) },
                    trailing = {
                        if (state.sendingCare?.limitPercent != null) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(BatteryCareRules.percent(care.limitPercent), style = IosType.body.tabular(), color = ios.secondaryLabel)
                                Icon(Icons.Filled.UnfoldMore, contentDescription = null, tint = ios.tertiaryLabel, modifier = Modifier.size(20.dp))
                            }
                        }
                    },
                )
                DropdownMenu(expanded = open && levelOn, onDismissRequest = { open = false }, offset = DpOffset(72.dp, 0.dp)) {
                    BatteryCareRules.LIMITS.forEach { p ->
                        DropdownMenuItem(
                            text = { Text(BatteryCareRules.percent(p)) },
                            trailingIcon = if (p == care.limitPercent) ({ Icon(Icons.Filled.Check, contentDescription = "Chosen", tint = MaterialTheme.colorScheme.primary) }) else null,
                            onClick = {
                                open = false
                                if (p != care.limitPercent) onChange(BatteryCarePatch(limitPercent = p))
                            },
                        )
                    }
                }
            }
        }
    }
    val error = state.careError
    if (error != null) {
        ToneCard(CardTone.ERROR, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 8.dp)) {
            BannerText(Icons.Filled.Error, null, error)
        }
    }
    GroupFooter(BatteryCareRules.WHY)
}
