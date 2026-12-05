# Veyra VPN

Veyra VPN is an Android VPN client for community-provided proxy servers and
user-supplied proxy or WireGuard/AmneziaWG configurations. Server availability
and privacy practices are controlled by each third-party provider, not by the
app.

The Android application ID is `com.veyra.vpn`. Before commercial
distribution, review all third-party component licenses and meet their
applicable distribution requirements. The sing-box-lx core and the Lyrebird
pluggable transport component are licensed under GPL-3.0; Tor Android is
BSD-3-Clause and IPtProxy is MIT-licensed. See
[`app/libs/LICENSE-sing-box`](app/libs/LICENSE-sing-box).

The app currently targets arm64-v8a and uses the sing-box-lx libbox binding,
pinned to commit
[`6dfb895`](https://github.com/Leadaxe/sing-box-lx/commit/6dfb895636cece10b961c2946b5987300a760daf).
GitHub Actions builds the AAR from this source and the pinned IPtProxy Go
source, so both use one gomobile runtime. This fork supplies AmneziaWG endpoint
support while retaining sing-box proxy protocols and Tor obfs4/webtunnel
transports. The checked-in `app/libs/libbox.aar` is not the generated unified
artifact; local builds need the `unified-libbox-aar` artifact from GitHub Actions.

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
files, full sing-box JSON, and zlib-compressed Base64 payloads wrapped in
`BEGIN/END ARGO VPN BRIDGE BLOCK` markers when they contain sing-box outbound
or config JSON. Tor Bridge lines are also supported, including standard,
obfs4, and webtunnel bridges; Tor runs locally and sing-box routes TCP through
its loopback SOCKS port. UDP is blocked in Tor-only profiles, and DNS uses
DNS-over-HTTPS through Tor. To prevent a Tor/sing-box routing loop, Android
excludes the Veyra app itself from VPN routing while a Tor profile is active;
other apps remain routed according to the profile. Non-standard `wg://` link
formats and Telegram file attachments are not accepted.

Settings can also store up to 20 HTTPS sync sources, one URL per line. Sources
may be raw proxy/WireGuard subscriptions or public Telegram web feeds using
`https://t.me/s/<channel>`; no Telegram account or session credentials are
used. Sync runs on demand or daily when a network is available. Link and bridge
sources are combined, while a full sing-box JSON or ARGO VPN BRIDGE BLOCK must
be the only successfully parsed source because complete configs cannot be
merged safely. A fetched config replaces the saved config for the next VPN
connection and does not restart an active tunnel. Failed or unsupported sources
are reported in Settings, and a failed refresh leaves the previous config
untouched.
