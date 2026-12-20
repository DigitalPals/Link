// Modified by DigitalPals for Link Gateway, 2026-12-15. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.privileged;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;

/**
 * Runs via the authorized Shizuku service or, with root, libsu's root service. Deliberately
 * narrow: no generic command execution is exposed to the app process.
 */
interface IPrivilegedService {
    /** Shizuku's UserService teardown hook; the code is fixed by Shizuku. */
    void destroy() = 16777114;

    int getUid() = 1;

    /**
     * Opens the call-audio tap (only valid while a call is ACTIVE) and returns the app end of a
     * SOCK_SEQPACKET pair: each packet is one 20 ms frame of mono PCM16LE at sampleRate. Reads deliver
     * downlink (far end), writes are injected into the uplink. Closing either end stops the tap.
     * method: 0 = auto, 1 = official interception API, 2 = legacy VOICE_DOWNLINK/TYPE_TELEPHONY.
     * sampleRate: 8000 or 16000; failures are reported without retrying at a different rate.
     */
    ParcelFileDescriptor openCallAudio(int method, int sampleRate) = 4;

    void closeCallAudio() = 5;

    /** One-line counters for the current/last tap. */
    String audioStats() = 6;

    /**
     * Silences local call output (true) or restores our changes. Redirection taps use audio mode;
     * direct taps mute the voice-call stream. Telecom manages microphone mute separately.
     * Muting requires an open tap; tap close attempts restoration. Returns observed state/failures.
     */
    String setLocalOutputMuted(boolean muted) = 7;

    /** Structured current/last tap and output restoration state. See CallAudioStatus. */
    Bundle callAudioStatus() = 12;

    /**
     * Refuse voice-call stream mute on direct taps from the next openCallAudio(), because it
     * previously stopped direct capture on this device. Kept for the helper process lifetime.
     */
    void setDirectOutputMuteBlocked(boolean blocked) = 13;

    /** Read-only calling checks. Do not query calls, change roles or grant permissions. */
    Bundle voiceHealth(String packageName) = 14;

    /** Full PCM frames accepted by the current injection track, or -1 on loss. */
    long injectedFrames() = 15;

    /**
     * Root helper only: allow MANAGE_ONGOING_CALLS and add the Telecom call companion entry for
     * packageName when either is missing. Never changes the default dialer or other roles, and
     * checks the dialer is unchanged. See CallAccessResult.
     */
    Bundle setUpCallAccess(String packageName) = 16;

    /**
     * Root helper only, read only: whether the SIM of this subscription asks for its PIN when the
     * Pixel starts. 1 on, 0 off, -1 not known. Never changes the PIN or its setting. See SimLock.
     */
    int simLock(int subscription) = 17;

    /**
     * Root helper only: the Pixel charger's charge_stop_level and charge_start_level as
     * [stop, start], or an empty array when the nodes are missing or unreadable. See ChargeLevels.
     */
    int[] chargeLevels() = 18;

    /**
     * Root helper only: writes the two charge levels (whole percentages,
     * 0 <= start < stop <= 100) and nothing else. True only when both read back as asked. See ChargeLevels.
     */
    boolean setChargeLevels(int stop, int start) = 19;

    /**
     * Root helper only: airplane mode on for about three seconds and off again, with fixed commands,
     * so the SIM registers on the mobile network afresh (Link's reconnect command). Only from off,
     * and never left on. True when it went on and is off again. See MobileReconnect.
     */
    boolean reconnectMobileNetwork() = 20;

    /**
     * Root or Shizuku helper: airplane mode off with the same fixed commands as the end of
     * reconnectMobileNetwork, for a reconnect that was cut off (the app's mark says Link turned it
     * on). Takes nothing from the app. True once it reads off. See MobileReconnect.end.
     */
    boolean endMobileReconnect() = 21;
}
