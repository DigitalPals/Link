# WhatsApp linked device

## Manage the link

The server uses one linked-device slot for all enrolled Link phones.
Installing another copy of Link needs no additional WhatsApp slot.
For changes, join home Wi-Fi, turn off Tailscale and unlock the phone
when prompted. These settings apply to **all** Link phones.

| Action | Effect |
| --- | --- |
| Pause | Disconnect the server from WhatsApp. No new sends, reads or alerts on Link. The primary phone keeps working. |
| Resume | Reconnect the same device and catch up on messages WhatsApp makes available. Check any uncertain send separately. |
| Read receipts | Choose whether opening a conversation asks WhatsApp to tell the sender. Turning this off still updates read state on your own devices. |
| Unlink | After confirmation, remove this server's session and inbox. If Link cannot confirm remote removal, also remove its entry under **Linked devices** on the primary phone. |
| Link | Show the pairing QR on another enrolled phone and scan it inside WhatsApp on the primary phone. Only the configured primary account can pair. |

If you lose one Link phone, revoke that phone in **Phones**. Unlinking
WhatsApp affects every Link phone and leaves other linked devices alone.
If WhatsApp removes the server, Link stops showing its history. Check
the primary phone before linking again. A new link starts a new inbox.

If a scan shows `account_mismatch`, check which account is active on
the primary phone. A mismatched scan cannot replace the existing account. If the
server reports a mismatch with an already stored session, stop the
service and check that the database and keys belong together. Neither
Link app can replace or remove that session. Never change the account
check to bypass a mismatch.
