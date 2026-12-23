# Blizko

**Your Mac, closer than ever.**

Blizko is an open-source remote desktop client for Android, designed specifically for macOS. Access your Mac from your Android phone or tablet with high-performance screen sharing, crisp Retina rendering, intuitive touch controls, and built-in Tailscale connectivity.

[Website](https://blizko.bystarlight.app) · [Downloads](https://github.com/starlight4you/Blizko/releases) · [Feedback](https://github.com/starlight4you/Blizko/issues)

## Features

### High-performance screen sharing

- Support for macOS native High Performance screen sharing.
- HEVC and H.264 video streaming.
- Standard screen sharing mode for broader compatibility.
- Automatic connection mode selection.
- Configurable bandwidth profiles for different network conditions.

### Retina display

- HiDPI rendering for sharp text and detailed visuals.
- Automatic, Retina (2×), and standard (1×) display modes.
- Adapt the remote desktop to your Android device's display or use your Mac's display configuration.

### Built-in Tailscale

- Access your Mac securely from outside your local network.
- Connect to your tailnet directly within Blizko.
- No separate Tailscale app required on your Android device.
- No manual port forwarding required when connecting through Tailscale.

### Designed for touch

- Direct touch and virtual trackpad interaction modes.
- Mouse movement, clicking, dragging, and scrolling.
- Physical keyboard support.
- macOS keyboard shortcuts and modifier keys, including Command, Option, Control, and Shift.
- Clipboard text pasting.
- Full-screen mode with collapsible session controls.

### Your Mac library

- Automatically discover Macs on your local network.
- Save and manage multiple Macs.
- Switch between grid and list layouts.
- Customize connection preferences for each Mac.
- View live connection statistics during remote sessions.

## Getting started

1. Install Blizko on your Android device.
2. On your Mac, open **System Settings → General → Sharing**.
3. Enable **Screen Sharing** and configure access permissions.
4. Open Blizko and select a discovered Mac, or add one manually using its hostname or IP address.
5. Connect using your authorized macOS account.

For remote access over the internet, connect your Mac and Blizko to the same Tailscale network.

## Requirements

- Android 9 or later.
- A Mac with Screen Sharing enabled.
- A compatible Mac and macOS version for High Performance screen sharing.
- A Tailscale account for optional remote access through Tailscale.

## Feedback

Bug reports, feature requests, and contributions are welcome. Please use [GitHub Issues](https://github.com/starlight4you/Blizko/issues) to share your feedback.

## Acknowledgements

Blizko is an independent Android application developed by Starlight.

Its core screen sharing implementation is substantially based on and adapted from [Marionette](https://github.com/TuringSoftware/Marionette), developed by Turing Software, LLC.

Special thanks to the Marionette developers and the open-source projects that make Blizko possible, including Tailscale, FFmpeg, remotex, and rootshell-vnc.

Blizko is not affiliated with or endorsed by Apple, Turing Software, or Tailscale.

## License

Copyright © 2026 Starlight.

Blizko is distributed under the [GNU General Public License v3.0 or later](LICENSE).

Portions derived from Marionette are Copyright © 2026 Turing Software, LLC, and are licensed under the [Apache License 2.0](LICENSE-APACHE). Other third-party components retain their respective licenses and copyright notices.

See [THIRD_PARTY.md](THIRD_PARTY.md) for detailed attribution and licensing information.

---

Made by [Starlight](https://bystarlight.app).
