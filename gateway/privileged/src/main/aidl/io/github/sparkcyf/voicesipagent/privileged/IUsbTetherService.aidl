package io.github.sparkcyf.voicesipagent.privileged;

import android.os.Bundle;

/**
 * Root-only Binder interface for USB tethering to a Whombat box and for restarting this Pixel.
 * Hosted in its own libsu RootService (UsbTetherRootService), separate from the call helper
 * (IPrivilegedService) and the Pixel settings service. Fixed operations only: nothing from the app
 * becomes a command, an interface name, an address or a tethering parameter. See USB.md.
 */
interface IUsbTetherService {
    /** Process UID of this service; the client accepts only UID 0. */
    int getUid() = 1;

    /**
     * Read only: USB tethering as Android's tethering service reports it now: the tethered USB
     * interface, this Pixel's private IPv4 address on it, and the upstream's transport. See
     * UsbTetherStatus.
     */
    Bundle tetherStatus() = 2;

    /**
     * Asks Android's tethering service for USB tethering with one fixed request (TETHERING_USB with
     * its default scope and addresses). Returns Android's TETHER_ERROR_* code, or
     * UsbTetherStatus.NO_ANSWER or UsbTetherStatus.UNAVAILABLE.
     */
    int startUsbTether() = 3;

    /** Withdraws USB tethering with the same fixed request. The same codes as startUsbTether. */
    int stopUsbTether() = 4;

    /**
     * Asks Android to restart the Pixel (PowerManager.reboot without a reason: a normal restart,
     * never recovery or safe mode). True once asked. The app decides when it may.
     */
    boolean reboot() = 5;
}
