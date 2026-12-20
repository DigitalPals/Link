# Modified by DigitalPals for Link Gateway, 2026-12-16. See gateway/licenses/THIRD_PARTY_NOTICES.md.
# Shizuku loads this Binder service from the APK in a separate app_process and
# invokes its Context constructor reflectively. Manifest keep rules do not cover it.
-keep class io.github.sparkcyf.voicesipagent.privileged.shell.PrivilegedService {
    public <init>(android.content.Context);
}
# libsu's root process loads the root helper by name and calls its no-argument constructor.
-keep class io.github.sparkcyf.voicesipagent.privileged.shell.RootHelperService {
    public <init>();
}
# libsu's root process loads the Pixel settings service by name and calls its no-argument constructor.
-keep class io.github.sparkcyf.voicesipagent.privileged.shell.PixelSettingsRootService {
    public <init>();
}
# libsu's root process loads the USB tethering service by name and calls its no-argument constructor.
-keep class io.github.sparkcyf.voicesipagent.privileged.shell.UsbTetherRootService {
    public <init>();
}
# The tethering service calls onUpstreamChanged, a @SystemApi default method that the public SDK leaves
# out. Nothing in the app calls it, so keep it by name and signature.
-keepclassmembers class io.github.sparkcyf.voicesipagent.privileged.shell.AndroidTetherPlatform$Callback {
    public void onUpstreamChanged(android.net.Network);
}
# AGP merges dependency consumer rules. Ordinary API calls and AIDL dispatch are
# visible to R8; do not keep the entire Shizuku/privileged packages.
