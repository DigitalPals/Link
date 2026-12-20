package io.github.sparkcyf.voicesipagent.privileged;

/**
 * Lightweight root-only Binder interface for managing a closed allowlist of Pixel device settings.
 * Hosted in its own libsu RootService (PixelSettingsRootService), completely separate from the
 * call helper (IPrivilegedService / RootHelperService). No shell strings, arbitrary setting keys,
 * or raw user input cross this boundary.
 */
interface IPixelSettingsService {
    /** Process UID of this helper; the client accepts only UID 0. */
    int getUid() = 1;

    /**
     * Reads one allowlisted field by its fixed numeric ID.
     * Returns the 32-bit value widened to long, Int.MIN_VALUE (widened) when a setting entry is
     * absent, or Long.MIN_VALUE on failure or unknown ID.
     */
    long readField(int fieldId) = 2;

    /**
     * Writes one allowlisted field by its fixed numeric ID, or deletes a setting entry when
     * value == Int.MIN_VALUE (settings only). Returns true only when the change took effect and
     * matched on readback.
     */
    boolean writeField(int fieldId, int value) = 3;
}
