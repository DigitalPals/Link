// Package contract is the shared contract of the Link call service.
//
// It holds everything the parts of Link agree on and nothing that decides how
// a part works inside:
//
//   - the device HTTP API (paths, request and response bodies, error codes),
//   - the local admin API used by the link-callsvc CLI on the container,
//   - the push payloads sent to iOS (APNs VoIP, and alert pushes for SMS and
//     line alerts) and Android (high-priority FCM), the encrypted caller of a
//     call.incoming push (per-device push keys, vectors in
//     testdata/push_caller.json), the line alerts, and the PushSender
//     interface that both senders implement,
//   - the call model: directions, states, allowed transitions, end reasons and
//     the Q.850 causes the service gives the Pixel leg,
//   - the shared call history: its outcomes, order, paging and retention,
//   - identifier, token and enrollment-code formats and the enrollment URI,
//   - the SIP naming the service and Asterisk share (device endpoints and the
//     one-time join extension),
//   - the country and carrier dialing profiles (shared vectors in
//     testdata/outbound_numbers.json and testdata/dialing_profiles.json) and the phone-number
//     redaction used in every log line,
//   - the apps' contact number key (ContactKey, vectors in
//     testdata/contact_numbers.json),
//   - the shared favourites (GET/PUT /v1/favourites, ValidateFavourites,
//     vectors in testdata/favourites_rules.json),
//   - the apps' contact search (SearchName and SearchNumber, vectors in
//     testdata/contact_search.json) and Recents folding (FoldHistory, vectors
//     in testdata/recents_folding.json),
//   - the Android app's in-app updates (GET /v1/app/android and its APK,
//     AndroidAppRelease),
//   - WhatsApp on Link (whatsapp.go: /v1/whatsapp/..., the whatsapp event and
//     the whatsapp.received push, text and number rules with vectors in
//     testdata/whatsapp_rules.json) and the private bridge to link-whatsapp
//     (whatsapp_bridge.go, examples in testdata/whatsapp_bridge),
//   - default timeouts and rate limits.
//
// The human-readable version of this contract is docs/call-service-api.md, the
// machine-readable one is server/callsvc/api/openapi.json, and
// server/callsvc/api/fixtures holds golden JSON examples that the Go, Swift and
// Kotlin code all decode in their tests. The tests in this package keep the
// three in step.
package contract
