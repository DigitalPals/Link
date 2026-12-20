/*
 * Copyright (c) 2010-2022 Belledonne Communications SARL.
 *
 * This file is part of mediastreamer2
 * (see https://gitlab.linphone.org/BC/public/mediastreamer2).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted for Link by DigitalPals on 2026-12-13. Kotlin test model of the receive path only.

package nl.digitalpals.link.sip

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Linphone's receive-side volume filter, line by line from mediastreamer2 5.5.47
 * (`src/audiofilters/msvolume.c`), in its light path: no AGC, no echo limiter and
 * no noise gate, as Link's calls run it (`speaker_agc_enabled` and `noisegate` are
 * off, and only the send-side filter has an echo-limiter peer).
 *
 * - [setDbGain] is `volume_set_db_gain`, which `Core.playbackGainDb` reaches through
 *   `set_playback_gain_db` (`coreapi/linphonecall.c`): the gain is `pow(10, dB / 10)`.
 * - [process] is `update_energy` then `apply_gain` on one chunk, as `volume_process` does.
 * - [playVolume] is `MS_VOLUME_GET`, which `Call.playVolume` returns: `10·log10(energy)`.
 *
 * It lets the JVM tests check what Link's settings do to the samples; the native
 * library itself only runs on a phone.
 */
internal class MsVolumeModel {
    private var energy = 0f
    private var gain = 1f
    private var staticGain = 1f
    private var fastUpramp = false

    /** Samples that `saturate()` cut off since the start. */
    var clipped = 0
        private set

    fun setDbGain(db: Float) {
        staticGain = 10.0.pow(db / 10.0).toFloat()
        gain = staticGain
    }

    fun playVolume(): Float = if (energy == 0f) MS_VOLUME_DB_LOWEST else 10f * log10(energy)

    /** One chunk through the filter, in place, as the decoder hands it on. */
    fun process(chunk: ShortArray) {
        updateEnergy(chunk)
        applyGain(chunk, staticGain)
    }

    private fun updateEnergy(signal: ShortArray) {
        var acc = 0f
        for (s in signal) acc += (s * s).toFloat()
        val en = ((sqrt((acc / signal.size).toDouble()) + 1) / MAX_E).toFloat()
        energy = en * COEF + energy * (1f - COEF)
    }

    private fun applyGain(m: ShortArray, tgain: Float) {
        if (gain < tgain) {
            if (gain < NG_FLOORGAIN) gain = NG_FLOORGAIN
            gain *= 1 + (if (fastUpramp) VOL_UPRAMP * 3 else VOL_UPRAMP)
            if (gain > tgain) gain = tgain
        } else if (gain > tgain) {
            gain *= 1 - VOL_DOWNRAMP
            if (gain < tgain) gain = tgain
            fastUpramp = false
        }
        val g = gain * NG_GAIN
        val intgain = (g * 4096).toInt()
        if (g != 1f) {
            for (i in m.indices) m[i] = saturate((m[i] * intgain) / 4096)
        }
    }

    private fun saturate(v: Int): Short {
        if (v > 32767 || v < -32767) clipped++
        return (if (v > 32767) 32767 else if (v < -32767) -32767 else v).toShort()
    }

    companion object {
        const val MS_VOLUME_DB_LOWEST = -120f
        private const val MAX_E = 32768 * 0.7f
        private const val COEF = 0.2f
        private const val VOL_UPRAMP = 0.4f
        private const val VOL_DOWNRAMP = 0.4f
        private const val NG_FLOORGAIN = 0.005f
        private const val NG_GAIN = 1f
    }
}
