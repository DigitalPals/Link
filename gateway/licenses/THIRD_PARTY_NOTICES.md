# Link Gateway

Link Gateway is a fork of [Voice SIP Agent v0.4.4](https://github.com/sparkcyf/android-voice-sip-agent/tree/eb9850ca35e5f558e41140889cf8fd64021125c7).
Copyright (C) 2026 sparkcyf. Link modifications copyright (C) 2026 DigitalPals.
From 2026-12-12 through 2026-12-20 DigitalPals changed the application,
build, local pairing, permissions, SIP and codec policy, telephony, diagnostics
and tests. The Gradle wrapper JAR was replaced with the upstream 9.6.0 JAR.
The original project credits AirSIM as background research. It includes no AirSIM code.

The following terms apply to the fork, including the Link changes in this directory.

> This program is free software; you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation; either version 2 of the License, or (at your option) any later version. See [Voice-SIP-Agent.txt](Voice-SIP-Agent.txt). As a special exception, linking with any library licensed under the Apache License, Version 2.0 is permitted, provided all other code complies with the GPL.

THIS SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO
THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT,
TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE. You use it entirely at your own risk.

This notice and the accompanying license texts are included
in the APK assets. The license of the separate Link clients is unchanged.

## Native libraries

| Software | License text | Source |
|---|---|---|
| PJSIP, PJMEDIA, PJLIB, PJSUA2 and SWIG interfaces 2.17 | [GPL-2.0-or-later](pjproject.txt) | [pjproject](https://github.com/pjsip/pjproject/tree/2.17) |
| libsrtp, Cisco Systems, Inc. | [BSD-3-Clause](libsrtp.txt) | [pjproject copy](https://github.com/pjsip/pjproject/tree/2.17/third_party/srtp) |
| resample, Julius O. Smith III and contributors | [LGPL-2.1](resample.txt) | [pjproject copy](https://github.com/pjsip/pjproject/tree/2.17/third_party/resample) |
| OpenSSL 3.5.9, The OpenSSL Project Authors | [Apache-2.0](Apache-2.0.txt) | [OpenSSL](https://github.com/openssl/openssl/tree/openssl-3.5.9) |
| libopus 1.6.1 | [BSD-3-Clause and patent notices](opus.txt) | [Xiph.Org](https://opus-codec.org/) |
| LLVM libc++ shared, Android NDK r28c | [Apache-2.0 WITH LLVM-exception](libc++.txt) and [libc++ and libc++abi notices](NDK-r28c-libcxx-NOTICE.txt) | [Android NDK](https://developer.android.com/ndk/downloads/older_releases) |

The OpenSSL version follows the actual v0.4.4 build script. Its notices still
listed 3.5.8. See the [PJSIP linking exception for OpenSSL](https://docs.pjsip.org/en/latest/overview/license_3rd_party.html).
The native sources, including their other notices, can be obtained and rebuilt
with the script and patches in gateway/sip-pjsua2/native at the same Link commit.
This rebuilds the statically linked parts of libpjsua2.so, including resample.

The patches in `gateway/sip-pjsua2/native` include PJPROJECT 2.17 source under
[GPL-2.0-or-later](pjproject.txt). The Gateway linking exception does not
change PJPROJECT’s terms.

* `pjsua_aud.c` and `stream.c` copyright (C) 2008-2011 Teluu Inc. and
  copyright (C) 2003-2008 Benny Prijono.
* `opus.c` copyright (C) 2015-2016 Teluu Inc. and copyright (C) 2012-2015
  Zaark Technology AB.

The [idle audio device fix](https://github.com/pjsip/pjproject/pull/5336)
was included on 2026-12-12. DigitalPals changed the RTP clock and Opus
bitrate handling on 2026-12-14.

## Managed code and tooling

[Kotlin standard library](https://github.com/JetBrains/kotlin),
[kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization),
[AndroidX annotations](https://android.googlesource.com/platform/frameworks/support),
[libsu 6.0.0 core and service](https://github.com/topjohnwu/libsu/tree/6.0.0), John Wu,
[ZXing core 3.5.3](https://github.com/zxing/zxing/tree/zxing-3.5.3), ZXing Authors,
and the [Gradle wrapper](https://github.com/gradle/gradle) use the
[Apache License 2.0](Apache-2.0.txt). The screen icons are vector paths from Google's
[Material Icons](https://github.com/google/material-design-icons) under the same licence.
DigitalPals adapted the paths for Android vector drawables.

[Shizuku API, provider, shared and AIDL 13.1.5](https://github.com/RikkaApps/Shizuku-API/tree/aaba9928f50f9df62c5e429318de14a0ed473480),
copyright (c) 2021 RikkaW, use the [MIT License](Shizuku-MIT.txt).

The two JSON files in `gateway/gateway/src/test/resources/whombat` are unchanged
[Whombat test fixtures](https://github.com/CybexBV/whombat/tree/1c081112201adcb8adedba8b990fca26543f8341/appliance/network/linkgateway/peer/testdata),
copyright 2026 Cybex BV. They retain [AGPL-3.0-only](https://github.com/CybexBV/whombat/blob/1c081112201adcb8adedba8b990fca26543f8341/LICENSE).
The repository’s root LICENSE includes the full text. These fixtures are test data only.

ZXing's NOTICE file credits Barcode4J: Copyright 2002-2010 Jeremias Märki and Copyright
2005-2006 Dietmar Bürkle; portions were contributed under section 5 of the Apache License
([contributors](http://barcode4j.sourceforge.net/contributors.html)).
Exact versions for the build are in gateway/gradle/libs.versions.toml and gateway/gradle/wrapper/gradle-wrapper.properties.
The wrapper, [SWIG](https://www.swig.org/legal.html), JUnit, Mockito and Robolectric are build or test tools.
