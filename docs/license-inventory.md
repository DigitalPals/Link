# Link license inventory

Copyright © 2026 DigitalPals. Original Link work is licensed under the
[GNU Affero General Public License, version 3 only](../LICENSE)
(`AGPL-3.0-only`). See [scope, credits and exceptions](../NOTICE.md)
for Gateway, the adapted Android test, artwork, fonts and other third-party material.

## Running a modified service

Under [AGPL section 13](https://www.gnu.org/licenses/agpl-3.0.html#section13),
if you modify the program and users interact with it remotely over a network,
prominently offer **all those users** the Corresponding Source of your running
version at no charge. This also applies on private networks. For example, put
a visible **Download source** link in the interface those users actually use.
Point it at a source archive matching the deployment, including your changes
and the scripts needed to build, install and run it. Include source for any
GPLv3 work incorporated under section 13. A link to an unmodified upstream
branch will not cover local changes. Keep runtime secrets and user data out
of the archive. Provide configuration templates instead.

## Distributing builds

This inventory describes the source checkout. A server bundle, APK or iPhone
archive can include additional software. Before sharing one, inspect the
exact build, preserve notices, supply the required Corresponding Source
and check the distribution channel. Building a local copy does not complete
these steps. See also the [source review checklist](source-review.md).

## Gateway

[The fork notice](../gateway/licenses/THIRD_PARTY_NOTICES.md) identifies Voice
SIP Agent v0.4.4 and covers the Link changes under GPL-2.0-or-later with a
specific Apache-2.0 linking exception. Keep that notice, all accompanying texts,
copyrights, dated modification notices and the no-warranty statement. Update the
change record for subsequent modifications. Preserve these in source and check
the APK assets. The exception has a limited scope. Check the terms of every
linked library independently.

Before conveying an APK, prepare the complete corresponding source for the
exact build under the applicable GPL terms. Include build and installation
scripts, native source, patches, configuration, interfaces, the binding
generator inputs and any installation information required by the chosen
license version. Verify a clean rebuild. Upstream download URLs alone can
disappear. The [pairing test source set](../gateway/pairing/build.gradle.kts)
also compiles the Android client’s AGPL-3.0-only QR code. It stays under
the client’s terms and is absent from the Gateway main source set. Keep
the QR source with the tests. For any combined test distribution, use the
GPLv3 option for applicable GPL-2.0-or-later code and check section 13 of
both licenses. Never ship private signing credentials.

| Component | Evidence and action |
| --- | --- |
| PJPROJECT 2.17, including PJSIP and PJMEDIA | The fork lists GPL-2.0-or-later. Preserve patches. Check the upstream OpenSSL exception and the selected GPL version for compatibility. |
| OpenSSL 3.5.9 and NDK r28c libc++ | Apache-2.0 and Apache-2.0 with LLVM exception respectively. Keep attribution, applicable NOTICE files, exceptions and changes. |
| libsrtp and libopus 1.6.1 | Retain BSD-3-Clause notices, disclaimers and Opus patent notices. Verify the exact bundled versions. |
| resample | The notice lists LGPL-2.1. Static linking needs a compliant relinking route. Preserve the library source, modifications and relinkable objects or equivalent permitted materials, plus instructions. Test replacing the library. |
| Managed code, icons and Gradle wrapper | Reconcile the version catalog, APK and existing Apache notices, including ZXing and its upstream credits. Check generated SWIG code and any runtime it contains. |

The [native build](../gateway/sip-pjsua2/native/build-pjsua2.sh) enables Opus
and G.711 and disables G.722 and video codecs. Check the final link map against
the build flags. Check codec patents and distribution rights in the intended
markets separately from copyright licenses.

## Android and iPhone clients

**Linphone SDK 5.5.47.**
The Android dependency is `org.linphone.no-video:linphone-sdk-android:5.5.47`.
The [published Android POM](https://download.linphone.org/maven_repository/org/linphone/no-video/linphone-sdk-android/5.5.47/linphone-sdk-android-5.5.47.pom)
names GPL v3, as does the Android license dialog. The iPhone project pins
`linphone-sdk-swift-ios` at `5.5.47-novideo` and its dialog names AGPL v3.

The [5.5.47 source license](https://github.com/BelledonneCommunications/linphone-sdk/blob/00e00e78db53175161f119f960f662806d29d2a9/LICENSE.txt)
is AGPL v3. In the [same revision's licensing notes](https://github.com/BelledonneCommunications/linphone-sdk/blob/00e00e78db53175161f119f960f662806d29d2a9/README.md#license),
Belledonne offers AGPL v3 or a proprietary license and explains why it considers
the usual GPL v3 terms applicable to client-side products. Link uses the SDK
in the mobile clients. This helps explain the two labels, but the POM alone
does not establish the terms of every component in either binary.

This source release includes a Kotlin adaptation of the upstream volume
filter for Android tests. The [original file](https://github.com/BelledonneCommunications/linphone-sdk/blob/00e00e78db53175161f119f960f662806d29d2a9/mediastreamer2/src/audiofilters/msvolume.c)
specifies AGPL-3.0-or-later. Its notice is preserved in the adaptation.
The compiled SDKs are separate downloads.

Before distributing either client, verify the upstream grants, exceptions
and source for each artifact, or obtain written commercial coverage.
Reconcile the in-app notices with the exact libraries shipped. For the copyleft route, check coverage of the combined applications,
corresponding source and build instructions, installation information where
required, and AGPL section 13 for modified network-interactive software where
applicable. Check signing, store restrictions and proprietary SDK compatibility
before offering downloads or store builds.

* The inspected Android AAR had SHA-256
  `2f25a6b54982a6ade90e46cc4ce5b5c28c1d436b6be57c57d839017489c1f652`.
  Its ARM64 MediaStreamer library contained G.722, Opus, A-law and μ-law
  encoder identifiers and Speex references. The archive also included SRTP,
  WebRTC, JSONCPP and libc++ libraries. No entry name in the AAR matched
  license, copying, copyright or notice. Obtain the actual
  texts and a full list of statically linked components. Symbols alone do not
  establish which code is distributed or under what terms.
* The [iPhone package manifest](https://github.com/BelledonneCommunications/linphone-sdk-swift-ios/blob/96e204546b03979a438c384670359e9503ffd74b/Package.swift)
  declares tester frameworks and `msopenh264` even with the no-video package.
  Its [license](https://github.com/BelledonneCommunications/linphone-sdk-swift-ios/blob/96e204546b03979a438c384670359e9503ffd74b/LICENSE.txt)
  contains AGPL v3. Inspect the final app bundle,
  remove unused frameworks where feasible, and establish OpenH264 binary,
  source, patent and attribution terms separately if retained. No iPhone
  archive was inspected in this review.
* Audit the resolved Android dependencies, including Firebase, Play services,
  the code scanner, Haze and ZXing. Check Google's SDK and service terms.
  Link grants no special permission to link proprietary Google libraries.
  Before distributing a combined APK, establish compatibility or replace
  those dependencies. Any additional permission would need to cover the
  relevant rights holders, including contributors and upstream SDK authors.
  Android packaging excludes some embedded license resources. Supply the
  required notices separately and verify them in the final APK.
* Retain Inter's SIL OFL 1.1 and DejaVu Sans Mono's Bitstream Vera and DejaVu
  notices. Review icons, artwork and branding rights for each deliverable.

### Binary input checks

The Android and Gateway wrapper JAR hashes matched Gradle's published
[8.14.3](https://services.gradle.org/distributions/gradle-8.14.3-wrapper.jar.sha256)
and [9.6.0](https://services.gradle.org/distributions/gradle-9.6.0-wrapper.jar.sha256)
checksums respectively. Check the distributions and downloaded dependencies
separately. Font metadata identifies Inter Variable and DejaVu Sans Mono
regular and bold. The three iPhone icon PNGs show the Link mark and contain
only IHDR, IDAT and IEND chunks. These checks cover the reviewed files only.
The Android Inter font matches `InterVariable.ttf` from the
[4.1 release](https://github.com/rsms/inter/releases/tag/v4.1) byte for byte.
Both DejaVu Sans Mono subsets retain the outlines and horizontal metrics of
the corresponding 2.37 fonts for all 95 printable ASCII characters.
[Notices](../NOTICE.md) include their license texts. Preserve them in builds.

## Server and optional services

The pinned Go module manifests and a Linux `CGO_ENABLED=0 go list -deps ./...`
review identified the following items. Check each release target again, including
the Go runtime, embedded code and transitive notices.

| Area | Findings and actions |
| --- | --- |
| Call service and SMS | The SMS module uses the standard library. The call service includes zeroconf/v2 (MIT), miekg/dns and Go extension modules (BSD-style). Preserve the matching notices. |
| WhatsApp bridge | The executable depends on `go.mau.fi/libsignal` v0.2.3, whose LICENSE contains GPL v3. GPLv3 and AGPLv3 section 13 permit combining covered works, with each part retaining its license and the AGPL network provision applying to the combination. Include both licenses and the matching source when distributing the combined program under those terms. `whatsmeow` and `util` carry MPL 2.0. Preserve notices and offer the covered source including modifications. Check account and platform terms separately. |
| Other bridge dependencies | Review the pinned SQLite and WASM components, QR encoder, protobuf, websocket and other MIT, BSD, ISC and Apache dependencies. Include embedded third-party texts and verify generated assets. |
| AI worker | The [bootstrap script](../deploy/ai/bootstrap.sh) downloads whisper.cpp, llama.cpp and optional model files. The embedded whisper.cpp patch contains [MIT-licensed upstream code](../licenses/whisper.cpp-MIT.txt). Verify the separate terms for each tool and model before redistributing them. |
| Audio clips | Keep recordings and installation-specific prompts out of source exports and builds. Review redistribution rights, model attribution and voice consent before sharing audio. |
| Asterisk | The deployment builds Asterisk 22.12.0 and separately downloads the x86-64 `codec_opus` 22.0_1.3.0 binary. Check Asterisk's GPL and exceptions, sound packs and the binary's own LICENSE before bundling or mirroring any of them. Digium’s September 2016 agreement for this module permits hosted services in section 2.1, but does not grant general redistribution rights. The Gateway’s libopus license is separate. |

For a release, record component versions, source revisions, artifact hashes,
license copies, modifications, rebuild evidence and the corresponding-source
delivery method. Retain the materials for the required period. If rights are
uncertain, omit the affected deliverable until they are resolved.
