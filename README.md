# Dual VPN Project

The Android app uses the arm64-v8a sing-box-lx libbox binding, pinned to
[`v1.14.7-lx.48`](https://github.com/Leadaxe/sing-box-lx/releases/tag/v1.14.7-lx.48).
GitHub Actions downloads the AAR and verifies its SHA-256 before building. This
fork supplies AmneziaWG endpoint support while retaining sing-box proxy
protocols.

The sing-box-lx core is licensed under GPL-3.0; see
[`app/libs/LICENSE-sing-box`](app/libs/LICENSE-sing-box).

Generated configurations route traffic and remote DNS through the selected
candidate, including WireGuard/AWG endpoints. They do not bypass private
addresses or `.ir` domains to a direct outbound. A started tunnel does not by
itself guarantee that its selected server is reachable.

Automatic collection includes `@prrofile_purple` alongside the existing
Telegram sources and limits the number of imported nodes per source. It scans
up to 20 pages of `@ConfigWireguard` history for single-peer WireGuard and
AmneziaWG profiles posted as text. Profiles are emitted as WireGuard endpoints
and included with VLESS, VMess, Trojan, and Shadowsocks candidates in the
`selector` and `urltest` groups. AWG 2.x/3.x obfuscation parameters are passed
through rather than discarded.

Manual configuration accepts single-peer WireGuard/AmneziaWG `.conf` text or
files. Non-standard `wg://` link formats and Telegram file attachments are not
accepted. The checked-in `app/libs/libbox.aar` is not the pinned AWG-enabled
artifact; local builds need the same AAR downloaded by the GitHub Actions
workflow.
