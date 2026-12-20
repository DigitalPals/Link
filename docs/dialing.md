# Choose a dialing profile

Use the same profile for the call service, Gateway, Android and iPhone. Choose it for the SIM in the Gateway. The setting controls outgoing cellular calls, SMS, favourites and callbacks. It never picks a SIM, changes a SIP route or enables international dialing in general.

| Profile | Allowed destinations | Voicemail shortcut and test call |
| --- | --- | --- |
| `nl-generic` | Dutch 01–07, 085, 088 and 0800 in national, +31 or 0031 form | Off |
| `nl-odido` | Same Dutch numbers plus `1233` for voice only | On |
| `be-generic` | Belgian mobile numbers starting with +3245 through +3249, followed by exactly seven digits | Off |

The self-hosted installer and APK builder default to `nl-generic`. Existing deployments and plain builds with no profile setting keep `nl-odido`. Only choose that profile when your line uses `1233` for voicemail. No profile permits texting a short code. For emergencies use the phone's own dialer.

## Configure all the parts

- Pass `--dialing-profile be-generic` to the [installer](install.md) for a Belgian line. The service reads `LINK_DIALING_PROFILE` from its environment at startup. Empty or unknown settings stop startup.
- Pass the same option after `build gateway` and `build link` in the [self-hosted APK commands](self-hosted-apps.md). For direct Gradle builds set `-PlinkDialingProfile=be-generic` on both builds. Keep the selection on subsequent updates.
- For iPhone, set `LINK_DIALING_PROFILE=be-generic` on the Xcode build or set the corresponding build setting in `ios/project.yml` before generating the project. Build your own app for this profile.

Replace `be-generic` with the profile you chose. None of the apps learns a more permissive profile from the network. The server validates every request and the Gateway independently accepts only exact canonical destinations from its own build. When selections differ, only numbers permitted by both can work. A generic server omits the voicemail test and refuses it even if an old client asks. A generic Gateway rejects `1233` even if an old server sends it.

## Dial safely

For a Belgian mobile, save the full number with its country code, for example `+32 470 12 34 56`. The service sends `+32470123456` to the Gateway. It refuses national input like `0470123456`, a trunk zero after `+32`, `0032` input and Belgian fixed lines. A Dutch profile treats a ten-digit national number starting with `04` as Dutch. Check saved contacts before changing country. Existing messages and call history can still contain numbers outside the selected profile.

## Incoming calls and texts

With `be-generic`, the Gateway converts a new caller ID or SMS sender like `0470123456` to `+32470123456` when it arrives on the selected SIM. The number must start with `045` through `049` and have exactly seven more digits, with no separators. You can call back or reply using the full number. Save the contact with `+32` so Link can match it. A contact saved only as `0470 12 34 56` could be Dutch and stays separate.

The Gateway uses a caller ID only when the network allows it to be shown. Other national caller IDs remain unavailable. An explicit international caller ID can still be displayed, even for a destination Link cannot call. The number alone does not verify who called or sent a text.

Update the Gateway to get this behavior. An older Belgian Gateway can leave the caller unknown or a text without a reply option. Existing history and queued texts keep their original numbers. For an old national thread, verify the country and start a new message with the full number.

If you enable the assistant, check the carrier's voicemail timeout and choose a shorter answer delay.

If you restore settings from another profile, Link keeps your known callers, retention period and budget. You can remove a saved caller at any time. Adding the number again, calling it or texting it requires the active profile to allow it. The installer refuses profile changes on retries.

The [dialing tests](../server/callsvc/contract/testdata/dialing_profiles.json) list the accepted forms and error codes. Carrier charges and service availability still depend on the SIM and plan. WhatsApp has its own separate address rules.
