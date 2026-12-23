# Third-party software

Blizko is licensed under the GNU General Public License, version 3 or later (GPL-3.0-or-later).
Original Android code is Copyright © 2026 Starlight; see https://blizko.bystarlight.app. Portions derived from Marionette are Copyright © 2026 Turing
Software, LLC, and licensed under the Apache License 2.0. The following third-party components are
included or linked:

| Component | Version | Licence | How it is used |
|---|---|---|---|
| [FFmpeg](https://ffmpeg.org) | 7.1 | LGPL-2.1-or-later | `libavcodec`, `libavutil` and `libswscale`, built with only the HEVC and H.264 decoders (`--disable-gpl --disable-nonfree --disable-version3`), linked statically into `libblizko_decoder.so`. Sources and build flags: `tools/build-ffmpeg.sh`; licence text: `app/src/main/cpp/ffmpeg/COPYING.LGPLv2.1`. |
| [Tailscale (`tsnet`)](https://tailscale.com) | 1.98.5 | BSD-3-Clause | Userspace WireGuard and gVisor netstack node compiled into `libblizko_tsnet.so` via Go `c-shared`, bridged through `libblizko_tsnet_jni.so`. Sources and build flags: `tailscale-go/`, `tools/build-tailscale.sh`. |
| [AndroidX](https://developer.android.com/jetpack/androidx) (AppCompat, Core, Activity, Lifecycle, RecyclerView) | per Gradle dependency | Apache-2.0 | UI and lifecycle |
| [Material Components for Android](https://github.com/material-components/material-components-android) | 1.14.0 | Apache-2.0 | UI components |
| [Kotlin coroutines](https://github.com/Kotlin/kotlinx.coroutines) | 1.9.0 | Apache-2.0 | Background work |

The protocol layouts and the SRTP, SRP, record-layer and rate-control implementations are ports of
Marionette's own Swift packages (`Packages/AppleScreenSharing`, `Packages/SwiftSRTP`), which are
Apache-2.0; the media-offer protobuf/property-list layout follows
[andrewtheguy/remotex](https://github.com/andrewtheguy/remotex) (MIT, © 2026 Andrew Chen), and the
receive-bandwidth estimator and media RTP extension follow
[rootshell-vnc](https://github.com/kitknox/rootshell-vnc) (MIT, © 2026 Rootshell LLC). The
`tools/fake_mac.py` test server is original to this tree and follows the same protocol notes.
