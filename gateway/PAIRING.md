# Link Gateway

## Pairing, switches and removal

1. On the Android phone with the Link app, turn Tailscale off and join the
   home Wi-Fi. Open Settings › Gateway. Its "Before you start" list checks
   this phone's Wi-Fi, Tailscale and Link's home address. Tap **Add
   gateway**. Link refuses an invitation to a phone on Tailscale (directly
   or through a subnet router) or any other network. A new invitation
   replaces one or a claim that is still open.
2. The app shows the invitation with the time left. On the Pixel, scan it
   in Link Gateway's setup (**Scan the code**, Gateway 0.10.0 and newer):
   the scanner works offline, keeps no picture and reads only an
   invitation. Or type its text, in short groups, with the Pixel's own
   keyboard (**Type it instead**). Then pair, all within five minutes.
   Spaces and line breaks don't matter (Gateway 0.9.2 and older: type it
   without spaces). Those are the only ways it reaches the Pixel. Never
   pass it through a shared or synced clipboard, a message, an email, a
   screenshot, another app's scanner or a camera's online scanner such as
   Lens. It works once, for five minutes, and only from the Pixel's
   reserved address, but treat it as a secret.
3. The Pixel claims it and shows a 16-character code. The app asks "Is this
   your Pixel?" with the Pixel's name, marked "not checked" (Gateway 0.9.3
   and newer send it), and all 16 characters of the claim's code. Check
   that every character matches the Pixel's code, then tap **Confirm**.
   Link pairs it with both switches off, and every phone gets a "Gateway
   paired" notice. If the code differs, or you didn't just type the
   invitation, tap **Not my Pixel**: it cancels the claim. Then add the
   gateway again; on the Pixel, tap Start over if it still shows the code.
4. Turn calls and texts on or off separately with the **Calls** and
   **Texts** switches in Settings › Gateway, or as root on Link with
   `link-callsvc gateway calls on|off` and `sms on|off`. Each change is
   saved first and discards earlier evidence: a route turned on works after
   the Pixel's next report (about 10 seconds). A switch alone never starts a
   route, and the Pixel is never told calls are on while Link sends no calls
   through it. Every phone gets a notice of each change. Apart from the
   switches, the page shows whether each route is ready right now and what
   the Pixel last reported: its SIM, mobile network, call audio and texts,
   its Link Gateway version (Gateway 0.9.4 and newer report it) and when
   Link last heard from it. Link keeps that version and time in memory only:
   after Link restarts they show again with the Pixel's next report.
5. Remove the Gateway with **Remove gateway** at the end of Settings ›
   Gateway or, as root on Link when the app can't reach Link, with
   `link-callsvc gateway revoke`. Link clears the pairing and drops its SIP
   account from Asterisk; the Pixel's next request is refused and it
   forgets the pairing. If Asterisk doesn't reload, the app shows that Link
   is still tidying up although the pairing is gone: remove it again until
   it succeeds (Link also retries every 15 seconds). Link keeps the
   Gateway's text journals, its certificate and its key. Pair again with a
   new invitation.

A pairing kept from Gateway 0.8.0 keeps working without a new code, with
its switches as they were. One made for the retired supervised trial shows
`legacy_trial`: it has no route and no switch until the owner removes it
and pairs again.
