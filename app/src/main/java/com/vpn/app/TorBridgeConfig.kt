package com.vpn.app

import org.json.JSONArray
import org.json.JSONObject

internal data class TorBridgeProfile(
    val lines: List<String>,
    val transports: Set<String>
) {
    fun toJson(outboundTag: String = DEFAULT_OUTBOUND_TAG): JSONObject =
        JSONObject()
            .put("bridges", JSONArray().also { bridges ->
                lines.forEach { bridges.put(it) }
            })
            .put("outbound_tag", outboundTag)

    companion object {
        const val DEFAULT_OUTBOUND_TAG = "tor-socks"
        private const val MAX_BRIDGES = 50
        private const val MAX_LINE_LENGTH = 2048
        private val endpointPattern =
            Regex("""^(?:\[[0-9a-f:.]+\]|[A-Za-z0-9.-]+):(\d{1,5})$""", RegexOption.IGNORE_CASE)
        private val fingerprintPattern = Regex("""^[0-9a-f]{40}$""", RegexOption.IGNORE_CASE)

        fun parse(input: String): TorBridgeProfile? {
            val lines = input.lineSequence()
                .map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith('#') }
                .toList()
            val candidates = lines.filter(::looksLikeBridgeLine)
            if (candidates.isEmpty()) return null

            require(lines.size == candidates.size) {
                "Enter Tor Bridge lines by themselves; mixed proxy or config input is not supported."
            }
            require(candidates.size <= MAX_BRIDGES) {
                "A maximum of $MAX_BRIDGES Tor bridges can be imported at once."
            }

            val normalized = candidates.map(::parseLine)
            return TorBridgeProfile(
                lines = normalized.distinct(),
                transports = normalized.mapNotNull(::transportForLine).toSet()
            )
        }

        fun parseLineIfValid(line: String): String? =
            try {
                parseLine(line.trim())
            } catch (_: IllegalArgumentException) {
                null
            }

        fun fromJson(json: JSONObject): TorBridgeProfile {
            val bridges = json.optJSONArray("bridges")
                ?: throw IllegalArgumentException("Tor bridge profile has no bridges.")
            val parsed = (0 until bridges.length()).map { index ->
                val line = bridges.optString(index)
                require(line.isNotBlank()) { "Tor bridge profile contains an empty bridge." }
                parseLine(line)
            }.distinct()
            require(parsed.isNotEmpty()) { "Tor bridge profile has no bridges." }
            require(parsed.size <= MAX_BRIDGES) {
                "A maximum of $MAX_BRIDGES Tor bridges can be configured."
            }
            return TorBridgeProfile(parsed, parsed.mapNotNull(::transportForLine).toSet())
        }

        private fun looksLikeBridgeLine(line: String): Boolean =
            line.startsWith("Bridge ", ignoreCase = true) ||
                line.startsWith("obfs4 ", ignoreCase = true) ||
                line.startsWith("webtunnel ", ignoreCase = true)

        private fun parseLine(rawLine: String): String {
            require(rawLine.length in 1..MAX_LINE_LENGTH) {
                "Tor bridge line is empty or too long."
            }
            require(rawLine.none { java.lang.Character.isISOControl(it) }) {
                "Tor bridge line contains an invalid control character."
            }

            val content = if (rawLine.startsWith("Bridge ", ignoreCase = true)) {
                rawLine.substringAfter(' ').trim()
            } else {
                rawLine
            }
            val fields = content.split(Regex("""\s+"""))

            val transport = fields.first().lowercase()
            val endpointIndex = if (transport == "obfs4" || transport == "webtunnel") 1 else 0
            require(fields.size > endpointIndex) { "Tor bridge line has no address." }
            validateEndpoint(fields[endpointIndex])

            when (transport) {
                "obfs4" -> {
                    require(fields.size >= 4 && fingerprintPattern.matches(fields[2])) {
                        "An obfs4 bridge requires an address, 40-character fingerprint, and cert parameter."
                    }
                    require(fields.drop(3).any { it.startsWith("cert=") && it.length > 5 }) {
                        "An obfs4 bridge requires a non-empty cert parameter."
                    }
                    require(fields.drop(3).all {
                        it.startsWith("cert=") || it.matches(Regex("""iat-mode=\d+"""))
                    }) { "The obfs4 bridge contains an unsupported parameter." }
                }

                "webtunnel" -> {
                    require(fields.size >= 4 && fingerprintPattern.matches(fields[2])) {
                        "A webtunnel bridge requires an address, 40-character fingerprint, and url parameter."
                    }
                    val url = fields.drop(3).firstOrNull { it.startsWith("url=") }
                        ?.substringAfter("url=")
                    require(!url.isNullOrBlank() && url.startsWith("https://", ignoreCase = true)) {
                        "A webtunnel bridge requires an HTTPS url parameter."
                    }
                    require(fields.drop(3).all {
                        it.startsWith("url=") || it.startsWith("ver=") ||
                            it.startsWith("cert=")
                    }) { "The webtunnel bridge contains an unsupported parameter." }
                }

                else -> {
                    require(fields.size <= 2) {
                        "Only standard, obfs4, and webtunnel Bridge lines are supported."
                    }
                    if (fields.size == 2) {
                        require(fingerprintPattern.matches(fields[1])) {
                            "A standard bridge fingerprint must contain 40 hexadecimal characters."
                        }
                    }
                }
            }

            return "Bridge $content"
        }

        private fun validateEndpoint(value: String) {
            val match = endpointPattern.matchEntire(value)
                ?: throw IllegalArgumentException("Tor bridge address must be host:port or [IPv6]:port.")
            val port = match.groupValues[1].toIntOrNull()
                ?: throw IllegalArgumentException("Tor bridge port is invalid.")
            require(port in 1..65535) { "Tor bridge port must be between 1 and 65535." }
        }

        private fun transportForLine(line: String): String? =
            line.removePrefix("Bridge ").substringBefore(' ')
                .lowercase()
                .takeIf { it == "obfs4" || it == "webtunnel" }
    }
}

internal fun createTorBridgeConfig(profile: TorBridgeProfile): JSONObject {
    val outboundTag = TorBridgeProfile.DEFAULT_OUTBOUND_TAG
    val config = JSONObject()
        .put(
            "log",
            JSONObject().put("disabled", false).put("level", "info").put("timestamp", true)
        )
        .put("tor", profile.toJson(outboundTag))
        .put(
            "outbounds",
            JSONArray()
                .put(JSONObject().put("type", "direct").put("tag", "direct"))
                .put(
                    JSONObject()
                        .put("type", "socks")
                        .put("tag", outboundTag)
                        .put("server", "127.0.0.1")
                        .put("server_port", 9050)
                )
        )
        .put(
            "route",
            JSONObject()
                .put("final", outboundTag)
                .put("auto_detect_interface", true)
        )

    addTunAndDns(config, dnsDetour = outboundTag)
    configureTorDns(config, outboundTag)
    return ConfigNormalizer.normalizeConfig(config)
}

internal fun configureTorDns(config: JSONObject, detour: String) {
    config.put(
        "dns",
        JSONObject()
            .put(
                "servers",
                JSONArray().put(
                    JSONObject()
                        .put("type", "https")
                        .put("tag", "tor-dns")
                        .put("server", "1.1.1.1")
                        .put("server_port", 443)
                        .put("path", "/dns-query")
                        .put(
                            "tls",
                            JSONObject()
                                .put("enabled", true)
                                .put("server_name", "cloudflare-dns.com")
                        )
                        .put("detour", detour)
                )
            )
            .put("final", "tor-dns")
            .put("strategy", "ipv4_only")
    )
}
