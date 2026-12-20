# Which phone can run Link Gateway?

Use one dedicated phone with a SIM that can make calls and send texts.
The APK needs ARM64 (`arm64-v8a`), Android 14 or newer and telephony.
A phone needs a working call helper for calls. Root is the usual choice.
Shizuku is another option. Texts can work on their own without
either. Link still pairs one phone and one selected SIM at a time.

## Compatibility database

Only the first row has recorded hardware evidence. “Ready” means that
Gateway and Link agreed the route could be used. Actual traffic and audible
speech need separate checks. An untested model or Android release has no
recorded result for any feature.

| Manufacturer and exact Android model | Android tested | Root and SIM | Calls and two-way speech | Texts | Battery controls | Restart |
| --- | --- | --- | --- | --- | --- | --- |
| Google Pixel 9 Pro XL | 17 (API 37) | Root helper running, selected SIM in service | Outbound call connected. Speech both ways still needs confirmation | Ready. No delivery claim | Stop and start levels read back at 80% and 75% | App update restarted Gateway. Cold boot unconfirmed |
| Google Pixel 6, Pixel 6 Pro, Pixel 6a | None | Untested | Untested | Untested | Disabled | Untested |
| Google Pixel 7, Pixel 7 Pro, Pixel 7a, Pixel Fold | None | Untested | Untested | Untested | Disabled | Untested |
| Google Pixel 8, Pixel 8 Pro, Pixel 8a | None | Untested | Untested | Untested | Disabled | Untested |
| Google Pixel 9, Pixel 9 Pro, Pixel 9 Pro Fold, Pixel 9a | None | Untested | Untested | Untested | Disabled | Untested |
| OnePlus CPH2449, CPH2581, CPH2653 | None | Untested | Untested | Untested | Disabled | Untested |
| Xiaomi 23127PN0CG, POCO 23113RKC6G | None | Untested | Untested | Untested | Disabled | Untested |
| Samsung SM-S918B, SM-S928B | None | Untested | Untested | Untested | Disabled | Untested |
| Nothing A065, A142 | None | Untested | Untested | Untested | Disabled | Untested |
| Other ARM64 phones | None | Untested | Untested | Untested | Disabled | Untested |

The reference row describes one installation. Repeat the checks after each system change.

The [profiles](pairing/src/main/kotlin/nl/digitalpals/link/gateway/pairing/PhoneProfile.kt)
use Android's manufacturer, brand, model, release, API level and supported
architectures. The family supplies setup advice. Other models from the named
manufacturers and the generic profile can try the same Android call, audio
and text paths. The selected SIM, permissions, helper and live route checks
still decide what works. A profile never changes dialing rules.

Only the reference combination can use the Google charger nodes or
Pixel sound and screen controls. On other combinations
Gateway leaves them alone even with root, a saved choice or a request
from Link or Whombat. Battery readings and Android's background-use check
still work independently. Restore any active controls before changing
Android releases. To support new controls, review the device's interfaces,
limits, read-back and undo behavior separately. A community report cannot
enable writes.

### If the Pixel changes Android versions

Before upgrading the Pixel 9 Pro XL, turn off battery care in Link with
Calls and root still on. Wait for **Battery care** to show **Off**. On the
Pixel, choose **Recovery › Sound and screen › Restore previous settings**
and wait for the restore to finish.

If Android has already changed, **Pixel controls paused** stays on Status
whenever the release or API level differs from Android 17 (API 37). This
includes Android 18 (API 38). **Review settings** opens Recovery, even
offline. The warning is independent of call and text readiness. Check both
routes again after a system change.

Use **Open Android settings** to check charging options, sounds, vibration,
media volume, screen timeout and wake gestures. Restore your preferences
there. The phone may charge past the saved limit and earlier sound or
screen changes can persist. Gateway keeps its local backups and cannot
apply or restore these controls on an unverified version. Keep Gateway
installed and leave its app storage intact.

## Check this phone

Tap **Check phone** on the welcome screen before pairing. This uses the
same local readings as Setup, with no permission or root request.
Android lists calling and messaging separately. These declarations tell
you which features to try. Neither grants a route. An active SIM can be
visible before one has been chosen. Root detected means the helper can
be tried. Only a connected helper verified as UID 0 shows as running as
root.

1. Choose root, Shizuku or texts only in step 1. Grant only the permissions
   you need. Check the phone's background and automatic startup restrictions
   in step 3. Android reports battery optimisation and background use.
   Check the manufacturer's own restrictions separately.
2. [Pair the selected SIM](PAIRING.md) and enable the desired routes in
   the Link app. Open **Setup › Check compatibility**. The first section
   uses current root, SIM, route, background use, charge limit and boot
   evidence. An off switch, missing permission or unknown state leaves
   other checks available. **Ready to try** means Status reports the
   route ready. An actual call or text is still needed.
3. Keep the step open. The display stays on while it is visible. With the
   other person's agreement, use your Link app and another phone to try
   the directions you want. Speak each way for at least ten seconds.
   Gateway watches the actual bridge. Five seconds of audio frames each
   way can include silence. After hanging up, ask the other person what
   they heard and answer the speech question for that call direction.
   Leave it unconfirmed if unsure. A one-way flow or an unanswered call
   shows separately. Each direction keeps its first successful result
   for this visit. Leave and reopen the check to start fresh.
4. For texts, **Sent** comes from Android. A delivery receipt upgrades that
   result. An incoming text counts as passed only when Link acknowledges
   storage. Check receipt on both phones yourself. Calls and texts may cost
   money. The compatibility check initiates neither.
5. On the reference phone, battery care needs root and
   Calls on. The charge result describes a read-back, without measuring a
   full charging cycle. To check a restart, first finish any live checks. Enable
   **Start by itself** and wait for an idle line. If you choose to restart
   the phone, do it yourself. Unlock once, reopen the check and look under
   **Recovery › After a restart**. Only a service start from an Android boot
   broadcast counts. A screen launch, app update or process restart does
   not. The record lasts for the service session. Check each route again.

If Android's phone app covers the check during a call, return within
three minutes. While hidden, Gateway can finish that call's check only.
It ignores new calls and texts for the check and clears speech answers.
Confirm them again before copying the report.

## Contribute a result voluntarily

Tap **Preview report** to read the entire snapshot. **Cancel** leaves the
clipboard alone. **Copy report** copies that snapshot even if a reading
has changed in the meantime. You decide whether and where to paste it.
Gateway has no submission endpoint. Clipboard software and the destination
you choose may keep a copy. Closing the check discards its live results
and your speech answers. Setup remembers only whether you finished or
skipped it.

The report includes a catalog model or a family label for an unlisted
phone, Android major version, ARM64 support and fixed results. It omits
the user-set name, raw model and build strings, personal identifiers,
SIM details, phone numbers, text content, recordings, network addresses,
timestamps, call lengths and logs. A rare model may still be recognizable.
The separate Recovery status report has more detail and isn't needed.

For a new database entry, check the exact public model and Android release
with the contributor. Record the observed results for each direction,
separate speech confirmation from frame flow and leave other features
untested. Distinguish an owner report from hardware checked by maintainers.
Never request private logs, pairing material, message contents or numbers.
