package com.vpn.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Html
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Base64 as JavaBase64
import java.util.zip.InflaterInputStream

private val CHANNELS = listOf(
    "BugFreeNet",
    "Eag1e_YT",
    "persianvpnhub",
    "ConfigWireguard",
    "prrofile_purple"
)
private const val MAX_NODES_PER_CHANNEL = 10
private const val MAX_NODES = MAX_NODES_PER_CHANNEL * 5
private const val MAX_WIREGUARD_HISTORY_PAGES = 20
private const val MAX_ARGO_BLOCK_BYTES = 256 * 1024
private const val MAX_ARGO_PAYLOAD_BYTES = 1024 * 1024
private const val UINT32_MAX = 4_294_967_295L
private val ARGO_BLOCK_REGEX = Regex(
    """BEGIN ARGO VPN BRIDGE BLOCK\s*(.*?)\s*END ARGO VPN BRIDGE BLOCK""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
)
private val ARGO_MARKER_REGEX =
    Regex("""(?:BEGIN|END)\s+ARGO\s+VPN\s+BRIDGE\s+BLOCK""", RegexOption.IGNORE_CASE)
private val LINK_REGEX = Regex(
    "(vless|vmess|trojan|ss)://[^\\s<>\"']+?(?=(?:vless|vmess|trojan|ss)://|\\s|$|[<>\"'])",
    RegexOption.IGNORE_CASE
)

private val SS_METHODS = setOf(
    "aes-128-gcm", "aes-192-gcm", "aes-256-gcm",
    "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
    "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm",
    "2022-blake3-chacha20-poly1305"
)

private class Parts(
    val user: String,
    val host: String,
    val port: Int,
    val params: Map<String, String>
)

private fun httpGet(url: String): String {
    val c = URL(url).openConnection() as HttpURLConnection
    c.setRequestProperty(
        "User-Agent",
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36"
    )
    c.connectTimeout = 15000
    c.readTimeout = 15000
    try {
        return c.inputStream.bufferedReader().use { it.readText() }
    } finally {
        c.disconnect()
    }
}

internal fun extractLinks(html: String): List<String> {
    val text = Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString()
    return LINK_REGEX.findAll(text).map { it.value.trimEnd('.', ',', ';') }.toList()
}

internal fun extractWireGuardConfigs(html: String): List<String> {
    val text = Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString()
    val configs = mutableListOf<String>()
    val current = mutableListOf<String>()
    var hasInterface = false
    var hasPeer = false

    fun finishConfig() {
        if (hasInterface && hasPeer) configs += current.joinToString("\n")
        current.clear()
        hasInterface = false
        hasPeer = false
    }

    for (line in text.lineSequence()) {
        val trimmed = line.trim()
        if (trimmed.equals("[Interface]", ignoreCase = true)) {
            finishConfig()
            current += "[Interface]"
            hasInterface = true
        } else if (trimmed.equals("[Peer]", ignoreCase = true) && hasInterface && !hasPeer) {
            current += "[Peer]"
            hasPeer = true
        } else if (hasInterface) {
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                finishConfig()
            } else if (
                trimmed.isEmpty() || trimmed.startsWith('#') || trimmed.startsWith(';') ||
                trimmed.contains('=')
            ) {
                current += line
            } else {
                finishConfig()
            }
        }
    }
    finishConfig()
    return configs
}

internal fun extractTorBridgeLines(html: String): List<String> {
    val text = Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString()
    return text.lineSequence()
        .map(String::trim)
        .mapNotNull(TorBridgeProfile::parseLineIfValid)
        .distinct()
        .toList()
}

internal fun containsTorBridgeLines(input: String): Boolean =
    TorBridgeProfile.parse(input) != null

internal fun parseArgoVpnBridgeBlock(input: String): JSONObject? {
    val matches = ARGO_BLOCK_REGEX.findAll(input).toList()
    if (matches.isEmpty()) {
        require(!ARGO_MARKER_REGEX.containsMatchIn(input)) {
            "The ARGO VPN BRIDGE BLOCK is incomplete; both BEGIN and END markers are required."
        }
        return null
    }
    require(matches.size == 1) { "Only one ARGO VPN BRIDGE BLOCK can be imported at a time." }

    val encoded = matches.single().groupValues[1].filterNot { it.isWhitespace() }
    require(encoded.isNotEmpty() && encoded.length <= MAX_ARGO_BLOCK_BYTES * 2) {
        "The ARGO VPN BRIDGE BLOCK is empty or too large."
    }
    val compressed = try {
        JavaBase64.getDecoder().decode(encoded)
    } catch (e: IllegalArgumentException) {
        try {
            JavaBase64.getUrlDecoder().decode(encoded)
        } catch (urlError: IllegalArgumentException) {
            throw IllegalArgumentException("The ARGO VPN BRIDGE BLOCK is not valid Base64.", urlError)
        }
    }
    require(compressed.size <= MAX_ARGO_BLOCK_BYTES) {
        "The ARGO VPN BRIDGE BLOCK is too large."
    }

    val payloadBytes = try {
        InflaterInputStream(ByteArrayInputStream(compressed)).use { inflater ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = inflater.read(buffer)
                if (count < 0) break
                require(output.size() + count <= MAX_ARGO_PAYLOAD_BYTES) {
                    "The decompressed ARGO VPN BRIDGE BLOCK is too large."
                }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    } catch (e: IllegalArgumentException) {
        throw e
    } catch (e: Exception) {
        throw IllegalArgumentException("The ARGO VPN BRIDGE BLOCK could not be decompressed.", e)
    }
    val payload = try {
        Charsets.UTF_8.newDecoder()
            .decode(java.nio.ByteBuffer.wrap(payloadBytes))
            .toString()
            .trim()
    } catch (e: Exception) {
        throw IllegalArgumentException("The decompressed ARGO payload is not valid UTF-8.", e)
    }
    require(payload.isNotEmpty()) { "The decompressed ARGO VPN BRIDGE BLOCK is empty." }
    TorBridgeProfile.parse(payload)?.let(::createTorBridgeConfig)?.let { return it }

    val root = try {
        JSONObject(payload)
    } catch (e: Exception) {
        throw IllegalArgumentException(
            "The ARGO VPN BRIDGE BLOCK was decompressed, but does not contain sing-box JSON.",
            e
        )
    }

    if (root.has("type") && !root.has("outbounds") && !root.has("endpoints")) {
        val type = root.optString("type")
        require(type.isNotBlank()) {
            "The ARGO payload outbound must specify a sing-box type."
        }
        require(!type.equals("tor", ignoreCase = true)) {
            "Tor bridge lines must be imported as a Tor Bridge profile, not a sing-box tor outbound."
        }
        val tag = root.optString("tag").ifBlank { "manual_node" }
        root.put("tag", tag)
        var directTag = "direct"
        var suffix = 1
        while (tag == directTag) directTag = "argo-direct-${suffix++}"
        val outbounds = JSONArray()
            .put(JSONObject().put("type", "direct").put("tag", directTag))
            .put(root)
        val config = JSONObject()
            .put("log", JSONObject().put("disabled", false).put("level", "info"))
            .put("outbounds", outbounds)
            .put("route", JSONObject().put("final", tag).put("auto_detect_interface", true))
        addTunAndDns(config, dnsDetour = tag)
        return ConfigNormalizer.normalizeConfig(config)
    }

    val outbounds = root.optJSONArray("outbounds")
    val endpoints = root.optJSONArray("endpoints")
    require(outbounds != null || endpoints != null) {
        "The ARGO payload must be a sing-box outbound object or a full sing-box config."
    }
    var usableNodes = 0
    for (array in listOfNotNull(outbounds, endpoints)) {
        for (index in 0 until array.length()) {
            val node = array.optJSONObject(index)
                ?: throw IllegalArgumentException("The ARGO sing-box config contains an invalid node.")
            val type = node.optString("type")
            require(type.isNotBlank()) {
                "Every ARGO sing-box outbound and endpoint must specify a type."
            }
            require(!type.equals("tor", ignoreCase = true)) {
                "Tor bridge lines must be imported as a Tor Bridge profile, not a sing-box tor outbound."
            }
            usableNodes++
        }
    }
    require(usableNodes > 0) { "The ARGO sing-box config does not contain any usable nodes." }
    return ConfigNormalizer.normalizeConfig(root)
}

private fun previousTelegramPage(html: String, channel: String): String? {
    val linkTag = Regex("""<link\b[^>]*>""", RegexOption.IGNORE_CASE)
        .findAll(html)
        .firstOrNull { Regex("""\brel=["']prev["']""", RegexOption.IGNORE_CASE).containsMatchIn(it.value) }
        ?.value ?: return null
    val href = Regex("""\bhref=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        .find(linkTag)
        ?.groupValues
        ?.get(1)
        ?.replace("&amp;", "&")
        ?: return null
    val page = try {
        URI("https://t.me").resolve(href)
    } catch (e: IllegalArgumentException) {
        return null
    }
    if (
        page.scheme != "https" || page.host !in setOf("t.me", "www.t.me") ||
        page.path != "/s/$channel"
    ) return null
    return page.toString()
}

private fun decode(s: String): String {
    return try {
        URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (e: Exception) {
        s
    }
}

private fun b64(s: String): String {
    val clean = s.trim().replace('-', '+').replace('_', '/')
    val padded = clean.padEnd((clean.length + 3) / 4 * 4, '=')
    return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
}

private fun queryMap(q: String): Map<String, String> {
    val map = HashMap<String, String>()
    for (pair in q.split("&")) {
        val i = pair.indexOf('=')
        if (i > 0) map[pair.substring(0, i)] = decode(pair.substring(i + 1))
    }
    return map
}

private fun splitHostPort(hp: String): Pair<String, Int>? {
    val idx = hp.lastIndexOf(':')
    if (idx <= 0) return null
    val host = hp.substring(0, idx).trim('[', ']')
    val port = hp.substring(idx + 1).trim('/').toIntOrNull() ?: return null
    if (host.isEmpty()) return null
    return Pair(host, port)
}

private fun splitUri(link: String): Parts? {
    val body = link.substringAfter("://")
    val noFrag = body.substringBefore('#')
    val query = noFrag.substringAfter('?', "")
    val main = noFrag.substringBefore('?')
    val at = main.lastIndexOf('@')
    if (at < 0) return null
    val user = decode(main.substring(0, at))
    val hp = splitHostPort(main.substring(at + 1)) ?: return null
    return Parts(user, hp.first, hp.second, queryMap(query))
}

private fun applyTlsAndTransport(
    o: JSONObject,
    p: Map<String, String>,
    host: String,
    defaultTls: Boolean
) {
    val security = (p["security"] ?: (if (defaultTls) "tls" else "none"))
        .trim()
        .lowercase()
    if (security == "tls" || security == "reality") {
        val tls = JSONObject()
        tls.put("enabled", true)
        val serverName = sequenceOf(p["sni"], p["peer"], p["host"], host)
            .firstOrNull { !it.isNullOrBlank() }
        if (serverName != null) tls.put("server_name", serverName)
        if (
            listOf(p["allowInsecure"], p["allow_insecure"], p["insecure"])
                .any { it == "1" || it.equals("true", ignoreCase = true) }
        ) {
            tls.put("insecure", true)
        }
        val alpn = p["alpn"]
            ?.split(",")
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
        if (!alpn.isNullOrEmpty()) tls.put("alpn", JSONArray(alpn))
        val fp = p["fp"]?.takeIf(String::isNotBlank)?.trim()
        if (!fp.isNullOrEmpty() || security == "reality") {
            val utls = JSONObject()
            utls.put("enabled", true)
            utls.put("fingerprint", if (fp.isNullOrEmpty()) "chrome" else fp)
            tls.put("utls", utls)
        }
        if (security == "reality") {
            val pbk = p["pbk"] ?: p["publicKey"] ?: p["public_key"]
            require(!pbk.isNullOrBlank()) {
                "Reality security requires the pbk (public key) parameter"
            }
            val reality = JSONObject()
            reality.put("enabled", true)
            reality.put("public_key", pbk)
            reality.put("short_id", p["sid"] ?: p["shortId"] ?: p["short_id"] ?: "")
            tls.put("reality", reality)
        }
        o.put("tls", tls)
    } else if (security != "none") {
        throw IllegalArgumentException("Unsupported security type: $security")
    } else {
        require(
            sequenceOf(
                "sni", "peer", "fp", "alpn", "pbk", "publicKey", "public_key",
                "sid", "shortId", "short_id",
                "allowInsecure", "allow_insecure", "insecure"
            )
                .none { !p[it].isNullOrBlank() }
        ) { "TLS parameters were provided while security is set to none" }
    }

    require(!p["headerType"].equals("http", ignoreCase = true)) {
        "Legacy HTTP header obfuscation is unsupported by sing-box"
    }

    when (p["type"]?.trim()?.lowercase()) {
        null, "", "tcp", "raw" -> {}
        "ws" -> {
            val t = JSONObject()
            t.put("type", "ws")
            t.put("path", p["path"] ?: "/")
            val h = p["host"]
            if (!h.isNullOrEmpty()) t.put("headers", JSONObject().put("Host", h))
            o.put("transport", t)
        }
        "http", "h2" -> {
            val t = JSONObject()
            t.put("type", "http")
            t.put("path", p["path"] ?: "/")
            val h = p["host"]?.split(",")?.map(String::trim)?.filter(String::isNotEmpty)
            if (!h.isNullOrEmpty()) t.put("host", JSONArray(h))
            o.put("transport", t)
        }
        "grpc" -> {
            val t = JSONObject()
            t.put("type", "grpc")
            t.put("service_name", p["serviceName"] ?: p["service_name"] ?: "")
            o.put("transport", t)
        }
        "httpupgrade" -> {
            val t = JSONObject()
            t.put("type", "httpupgrade")
            t.put("path", p["path"] ?: "/")
            val h = p["host"]
            if (!h.isNullOrEmpty()) t.put("host", h)
            o.put("transport", t)
        }
        else -> throw IllegalArgumentException("Unsupported transport type: ${p["type"]}")
    }
}

private fun parseVless(link: String, tag: String): JSONObject? {
    val u = splitUri(link)
        ?: throw IllegalArgumentException("Malformed VLESS link: expected vless://uuid@host:port")
    if (u.user.isEmpty()) throw IllegalArgumentException("VLESS UUID is missing")
    if (u.port !in 1..65535) {
        throw IllegalArgumentException("VLESS server port must be between 1 and 65535")
    }
    val encryption = u.params["encryption"]
    if (encryption != null && !encryption.equals("none", ignoreCase = true)) {
        throw IllegalArgumentException("Unsupported VLESS encryption: $encryption (only none is supported)")
    }
    val o = JSONObject()
    o.put("type", "vless")
    o.put("tag", tag)
    o.put("server", u.host)
    o.put("server_port", u.port)
    o.put("uuid", u.user)
    val flow = u.params["flow"]?.takeIf(String::isNotBlank)
    if (flow != null) {
        require(flow == "xtls-rprx-vision") { "Unsupported VLESS flow: $flow" }
        require(u.params["security"]?.trim()?.lowercase() in setOf("tls", "reality")) {
            "VLESS flow $flow requires TLS or Reality security"
        }
        o.put("flow", flow)
    }
    applyTlsAndTransport(o, u.params, u.host, false)
    return o
}

private fun parseTrojan(link: String, tag: String): JSONObject? {
    val u = splitUri(link)
        ?: throw IllegalArgumentException("Malformed Trojan link: expected trojan://password@host:port")
    require(u.user.isNotEmpty()) { "Trojan password is missing" }
    require(u.port in 1..65535) { "Trojan server port must be between 1 and 65535" }
    require(u.params["security"]?.trim()?.lowercase() != "none") {
        "Trojan requires TLS; security=none is invalid"
    }
    val o = JSONObject()
    o.put("type", "trojan")
    o.put("tag", tag)
    o.put("server", u.host)
    o.put("server_port", u.port)
    o.put("password", u.user)
    applyTlsAndTransport(o, u.params, u.host, true)
    return o
}

private fun parseVmess(link: String, tag: String): JSONObject? {
    val j = try {
        JSONObject(b64(link.substringAfter("://").substringBefore('#')))
    } catch (e: Exception) {
        throw IllegalArgumentException(
            "Malformed VMess link: expected vmess:// followed by base64-encoded JSON",
            e
        )
    }
    val server = j.optString("add")
    val port = j.optString("port").toIntOrNull()
        ?: throw IllegalArgumentException("VMess server port is missing or invalid")
    val id = j.optString("id")
    require(server.isNotEmpty()) { "VMess server address is missing" }
    require(id.isNotEmpty()) { "VMess UUID is missing" }
    require(port in 1..65535) { "VMess server port must be between 1 and 65535" }

    val p = HashMap<String, String>()
    p["security"] = if (j.optString("tls").equals("tls", ignoreCase = true)) "tls" else "none"
    p["sni"] = j.optString("sni")
    p["type"] = j.optString("net")
    p["host"] = j.optString("host")
    p["path"] = j.optString("path")
    p["serviceName"] = j.optString("path")
    p["fp"] = j.optString("fp")
    p["alpn"] = j.optString("alpn")
    p["headerType"] = j.optString("type")
    p.entries.removeAll { it.value.isEmpty() }

    val o = JSONObject()
    o.put("type", "vmess")
    o.put("tag", tag)
    o.put("server", server)
    o.put("server_port", port)
    o.put("uuid", id)
    o.put("security", j.optString("scy").ifEmpty { "auto" })
    o.put("alter_id", j.optString("aid").toIntOrNull() ?: 0)
    applyTlsAndTransport(o, p, server, false)
    return o
}

private fun parseSs(link: String, tag: String): JSONObject? {
    val body = link.substringAfter("://").substringBefore('#')
    require(!body.contains("plugin=")) {
        "Shadowsocks plugin parameters are unsupported"
    }
    val main = body.substringBefore('?')

    val userInfo: String
    val hostPort: String
    if (main.contains("@")) {
        val at = main.lastIndexOf('@')
        val up = main.substring(0, at)
        userInfo = if (up.contains(":")) decode(up) else b64(up)
        hostPort = main.substring(at + 1)
    } else {
        val d = b64(main)
        val at = d.lastIndexOf('@')
        require(at >= 0) { "Malformed Shadowsocks link: missing server address" }
        userInfo = d.substring(0, at)
        hostPort = d.substring(at + 1)
    }

    val method = userInfo.substringBefore(':')
    val password = userInfo.substringAfter(':', "")
    require(method in SS_METHODS) { "Unsupported Shadowsocks cipher: $method" }
    require(password.isNotEmpty()) { "Shadowsocks password is missing" }
    val hp = splitHostPort(hostPort)
        ?: throw IllegalArgumentException("Malformed Shadowsocks link: expected host:port")
    require(hp.second in 1..65535) {
        "Shadowsocks server port must be between 1 and 65535"
    }

    val o = JSONObject()
    o.put("type", "shadowsocks")
    o.put("tag", tag)
    o.put("server", hp.first)
    o.put("server_port", hp.second)
    o.put("method", method)
    o.put("password", password)
    return o
}

internal fun parseProxyLink(link: String, tag: String): JSONObject? {
    return try {
        when {
            link.startsWith("vless://", ignoreCase = true) -> parseVless(link, tag)
            link.startsWith("vmess://", ignoreCase = true) -> parseVmess(link, tag)
            link.startsWith("trojan://", ignoreCase = true) -> parseTrojan(link, tag)
            link.startsWith("ss://", ignoreCase = true) -> parseSs(link, tag)
            else -> null
        }
    } catch (e: Exception) {
        null
    }
}

internal fun parseManualProxyLink(link: String, tag: String): JSONObject {
    require(link.isNotBlank()) { "Proxy link is empty" }
    val candidates = LINK_REGEX.findAll(link)
        .map { it.value.trimEnd(',', '.', ';', ')', ']', '}') }
        .filter(String::isNotBlank)
        .toList()
    require(candidates.isNotEmpty()) { "No supported proxy link was found" }

    var lastError: IllegalArgumentException? = null
    for (candidate in candidates) {
        try {
            return parseManualProxyCandidate(candidate, tag)
        } catch (e: IllegalArgumentException) {
            lastError = e
        } catch (e: Exception) {
            lastError = IllegalArgumentException("Invalid proxy link", e)
        }
    }
    throw lastError ?: IllegalArgumentException("No valid proxy link was found")
}

private fun parseManualProxyCandidate(link: String, tag: String): JSONObject {
    val protocol = link.substringBefore("://").lowercase()
    val schemeSeparator = link.indexOf("://")
    val normalizedLink =
        link.substring(0, schemeSeparator).lowercase() + link.substring(schemeSeparator)
    val node = when (protocol) {
        "vless" -> parseVless(normalizedLink, tag)
        "vmess" -> parseVmess(normalizedLink, tag)
        "trojan" -> parseTrojan(normalizedLink, tag)
        "ss" -> parseSs(normalizedLink, tag)
        else -> throw IllegalArgumentException("Unsupported proxy link: $protocol")
    }
    return node ?: throw IllegalArgumentException("Invalid $protocol link or unsupported parameters")
}

private fun parseUnsignedValue(key: String, value: String): Long {
    val number = value.trim().toLongOrNull()
        ?: throw IllegalArgumentException("WireGuard setting '$key' must be an unsigned integer")
    require(number in 0..UINT32_MAX) {
        "WireGuard setting '$key' must be between 0 and $UINT32_MAX"
    }
    return number
}

private fun putUnsignedValue(target: JSONObject, key: String, value: String) {
    target.put(key, parseUnsignedValue(key, value))
}

private fun putUnsignedValueOrRange(target: JSONObject, key: String, value: String) {
    val parts = value.trim().split('-')
    require(parts.size in 1..2) { "WireGuard setting '$key' has an invalid range" }
    val start = parseUnsignedValue(key, parts[0])
    val end = if (parts.size == 2) parseUnsignedValue(key, parts[1]) else start
    require(start <= end) { "WireGuard setting '$key' range start exceeds its end" }
    if (start == end) target.put(key, start)
    else target.put(key, "$start-$end")
}

internal fun parseWireGuardConfig(configText: String, tag: String): JSONObject {
    val sections = mutableListOf<Pair<String, MutableMap<String, String>>>()
    var currentSection: MutableMap<String, String>? = null

    for (line in configText.lineSequence()) {
        val content = line.removePrefix("\uFEFF").substringBefore('#').substringBefore(';').trim()
        if (content.isEmpty()) continue
        if (content.startsWith("[") && content.endsWith("]")) {
            val name = content.substring(1, content.length - 1).trim()
            require(name.equals("Interface", ignoreCase = true) ||
                name.equals("Peer", ignoreCase = true)) {
                "Unsupported WireGuard section: $name"
            }
            val section = mutableMapOf<String, String>()
            sections += name to section
            currentSection = section
            continue
        }

        val section = currentSection
            ?: throw IllegalArgumentException("WireGuard setting appears before a section")
        val separator = content.indexOf('=')
        require(separator > 0) { "Invalid WireGuard setting: $content" }
        val key = content.substring(0, separator).trim().lowercase()
        val value = content.substring(separator + 1).trim()
        require(value.isNotEmpty()) { "WireGuard setting '$key' is empty" }
        require(section.put(key, value) == null) { "Duplicate WireGuard setting: $key" }
    }

    val interfaceSection = sections
        .filter { it.first.equals("Interface", ignoreCase = true) }
        .map { it.second }
        .singleOrNull()
        ?: throw IllegalArgumentException("WireGuard config must contain one [Interface] section")
    val peer = sections
        .filter { it.first.equals("Peer", ignoreCase = true) }
        .map { it.second }
        .singleOrNull()
        ?: throw IllegalArgumentException("WireGuard config must contain one [Peer] section")

    fun required(section: Map<String, String>, key: String): String =
        section[key]?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("WireGuard setting '$key' is required")

    val addresses = required(interfaceSection, "address")
        .split(',')
        .map(String::trim)
        .filter(String::isNotEmpty)
    require(addresses.isNotEmpty()) { "WireGuard interface address is missing" }

    val allowedIps = required(peer, "allowedips")
        .split(',')
        .map(String::trim)
        .filter(String::isNotEmpty)
    require(allowedIps.any { it == "0.0.0.0/0" || it == "::/0" }) {
        "WireGuard AllowedIPs must include 0.0.0.0/0 or ::/0 for full-tunnel mode"
    }

    val endpoint = splitHostPort(required(peer, "endpoint"))
        ?: throw IllegalArgumentException("WireGuard Endpoint must be host:port")
    require(endpoint.second in 1..65535) { "WireGuard endpoint port is invalid" }

    val endpointOptions = JSONObject()
        .put("type", "wireguard")
        .put("tag", tag)
        .put("address", JSONArray(addresses))
        .put("private_key", required(interfaceSection, "privatekey"))
    val peerOptions = JSONObject()
        .put("address", endpoint.first)
        .put("port", endpoint.second)
        .put("public_key", required(peer, "publickey"))
        .put("allowed_ips", JSONArray(allowedIps))

    peer["presharedkey"]?.let { peerOptions.put("pre_shared_key", it) }
    peer["persistentkeepalive"]?.let {
        putUnsignedValueOrRange(peerOptions, "persistent_keepalive_interval", it)
    }
    peer["reserved"]?.let { value ->
        val reserved = JSONArray()
        value.split(',').forEach {
            val byteValue = it.trim().toIntOrNull()
                ?: throw IllegalArgumentException("WireGuard Reserved must contain byte values")
            require(byteValue in 0..255) { "WireGuard Reserved values must be between 0 and 255" }
            reserved.put(byteValue)
        }
        peerOptions.put("reserved", reserved)
    }

    val interfaceKeys = setOf(
        "address", "privatekey", "listenport", "mtu", "dns", "table", "saveconfig",
        "jc", "jmin", "jmax", "s1", "s2", "s3", "s4",
        "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5",
        "id", "ip", "ib", "headerprotectionkey", "contentpaddingaddition",
        "rekeyaftertime", "rekeytimeout", "rejectaftertime", "keepalivetimeout",
        "maxhandshakeattempts", "randomtrailers", "disablecookies"
    )
    val unsupportedInterfaceKeys = interfaceSection.keys - interfaceKeys
    require(unsupportedInterfaceKeys.isEmpty()) {
        "Unsupported WireGuard interface setting: ${unsupportedInterfaceKeys.first()}"
    }
    val unsupportedPeerKeys = peer.keys -
        setOf("publickey", "presharedkey", "endpoint", "allowedips", "persistentkeepalive", "reserved")
    require(unsupportedPeerKeys.isEmpty()) {
        "Unsupported WireGuard peer setting: ${unsupportedPeerKeys.first()}"
    }

    interfaceSection["listenport"]?.let {
        val port = it.toIntOrNull()
            ?: throw IllegalArgumentException("WireGuard ListenPort is invalid")
        require(port in 0..65535) { "WireGuard ListenPort must be between 0 and 65535" }
        if (port > 0) endpointOptions.put("listen_port", port)
    }
    interfaceSection["mtu"]?.let {
        val mtu = it.toIntOrNull()
            ?: throw IllegalArgumentException("WireGuard MTU is invalid")
        require(mtu in 576..9000) { "WireGuard MTU must be between 576 and 9000" }
        endpointOptions.put("mtu", mtu)
    }
    for (key in listOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4")) {
        interfaceSection[key]?.let { putUnsignedValue(endpointOptions, key, it) }
    }
    for (key in listOf("h1", "h2", "h3", "h4")) {
        interfaceSection[key]?.let { putUnsignedValueOrRange(endpointOptions, key, it) }
    }
    for (key in listOf("contentpaddingaddition", "rekeyaftertime", "rekeytimeout",
            "rejectaftertime", "keepalivetimeout", "maxhandshakeattempts")) {
        interfaceSection[key]?.let {
            val jsonKey = when (key) {
                "contentpaddingaddition" -> "content_padding_addition"
                "rekeyaftertime" -> "rekey_after_time"
                "rekeytimeout" -> "rekey_timeout"
                "rejectaftertime" -> "reject_after_time"
                "keepalivetimeout" -> "keepalive_timeout"
                else -> "max_handshake_attempts"
            }
            putUnsignedValueOrRange(endpointOptions, jsonKey, it)
        }
    }
    for (key in listOf("i1", "i2", "i3", "i4", "i5")) {
        interfaceSection[key]?.let { endpointOptions.put(key, it) }
    }
    for (key in listOf("id", "ip", "ib", "headerprotectionkey")) {
        interfaceSection[key]?.let {
            val jsonKey = if (key == "headerprotectionkey") "header_protection_key" else key
            endpointOptions.put(jsonKey, if (key == "ip" || key == "ib") it.lowercase() else it)
        }
    }
    for (key in listOf("randomtrailers", "disablecookies")) {
        interfaceSection[key]?.let {
            val boolean = when (it.lowercase()) {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException(
                    "WireGuard setting '$key' must be true or false"
                )
            }
            endpointOptions.put(
                if (key == "randomtrailers") "random_trailers" else "disable_cookies",
                boolean
            )
        }
    }
    endpointOptions.put("peers", JSONArray().put(peerOptions))
    return endpointOptions
}

internal fun nodeIdentity(node: JSONObject): String {
    val identity = JSONObject()
    node.keys().asSequence().filter { it != "tag" }.sorted().forEach { key ->
        identity.put(key, node.get(key))
    }
    return identity.toString()
}

private fun isWireGuardConfig(input: String): Boolean =
    input.lineSequence()
        .map { it.removePrefix("\uFEFF").trim() }
        .firstOrNull { it.isNotEmpty() && !it.startsWith('#') && !it.startsWith(';') }
        ?.equals("[Interface]", ignoreCase = true) == true

private fun saveToDownloads(context: Context, name: String, text: String): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
    return try {
        val resolver = context.contentResolver
        resolver.delete(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            MediaStore.MediaColumns.DISPLAY_NAME + "=?",
            arrayOf(name)
        )
        val values = ContentValues()
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            false
        } else {
            val stream = resolver.openOutputStream(uri)
            if (stream == null) {
                false
            } else {
                stream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                true
            }
        }
    } catch (e: Exception) {
        false
    }
}

suspend fun buildConfig(
    context: Context,
    onStatusUpdate: (String) -> Unit
): Boolean {
    return withContext(Dispatchers.IO) {
        try {
            val report = StringBuilder()
            val nodes = JSONArray()
            val endpoints = JSONArray()
            val nodeTags = JSONArray()
            val seen = HashSet<String>()
            val torBridges = linkedSetOf<String>()

            for (channel in CHANNELS) {
                if (nodeTags.length() >= MAX_NODES) break
                report.appendLine("در حال خواندن @$channel ...")
                onStatusUpdate(report.toString())

                var added = 0
                var addedProxies = 0
                var linkCount = 0
                var wireGuardConfigCount = 0
                var invalidWireGuardConfigs = 0
                var torBridgeLineCount = 0
                var nextPageUrl: String? = "https://t.me/s/$channel"
                val visitedPages = mutableSetOf<String>()
                val pageLimit = if (channel == "ConfigWireguard") {
                    MAX_WIREGUARD_HISTORY_PAGES
                } else {
                    1
                }
                var pageCount = 0

                while (
                    nextPageUrl != null &&
                    pageCount < pageLimit &&
                    nodeTags.length() < MAX_NODES &&
                    added < MAX_NODES_PER_CHANNEL
                ) {
                    val pageUrl = nextPageUrl
                    if (!visitedPages.add(pageUrl)) break
                    val page = try {
                        httpGet(pageUrl)
                    } catch (e: Exception) {
                        report.appendLine("@$channel: خطای دریافت صفحه - ${e.localizedMessage}")
                        break
                    }
                    pageCount++
                    val links = extractLinks(page)
                    val wireGuardConfigs = extractWireGuardConfigs(page)
                    val pageTorBridges = extractTorBridgeLines(page)
                    torBridgeLineCount += pageTorBridges.size
                    torBridges.addAll(pageTorBridges.take((50 - torBridges.size).coerceAtLeast(0)))
                    linkCount += links.size
                    wireGuardConfigCount += wireGuardConfigs.size

                    val proxyLimit = if (
                        channel == "ConfigWireguard" || wireGuardConfigs.isNotEmpty()
                    ) {
                        MAX_NODES_PER_CHANNEL - 1
                    } else {
                        MAX_NODES_PER_CHANNEL
                    }
                    for (link in links) {
                        if (
                            nodeTags.length() >= MAX_NODES ||
                            added >= MAX_NODES_PER_CHANNEL ||
                            addedProxies >= proxyLimit
                        ) break
                        val tag = "${channel}_n${nodeTags.length()}"
                        val node = parseProxyLink(link, tag) ?: continue
                        if (!seen.add(nodeIdentity(node))) continue
                        nodes.put(node)
                        nodeTags.put(tag)
                        added++
                        addedProxies++
                    }

                    for (profile in wireGuardConfigs) {
                        if (nodeTags.length() >= MAX_NODES || added >= MAX_NODES_PER_CHANNEL) break
                        val tag = "${channel}_wg${nodeTags.length()}"
                        val node = try {
                            parseWireGuardConfig(profile, tag)
                        } catch (e: IllegalArgumentException) {
                            invalidWireGuardConfigs++
                            continue
                        }
                        if (!seen.add(nodeIdentity(node))) continue
                        endpoints.put(node)
                        nodeTags.put(tag)
                        added++
                    }
                    nextPageUrl = if (
                        channel == "ConfigWireguard" && added < MAX_NODES_PER_CHANNEL
                    ) {
                        previousTelegramPage(page, channel)
                    } else {
                        null
                    }
                }

                report.appendLine(
                    "@$channel: $linkCount لینک، $wireGuardConfigCount فایل WireGuard، " +
                        "$added نود قابل استفاده، $pageCount صفحه" +
                        if (invalidWireGuardConfigs > 0) {
                            "، $invalidWireGuardConfigs فایل WireGuard نامعتبر"
                        } else {
                            ""
                        }
                )
                if (torBridgeLineCount > 0) {
                    report.appendLine(
                        "@$channel: $torBridgeLineCount Tor bridge entries detected."
                    )
                }
                onStatusUpdate(report.toString())
            }

            if (nodeTags.length() == 0 && torBridges.isEmpty()) {
                report.appendLine("هیچ نود قابل استفاده‌ای پیدا نشد.")
                onStatusUpdate(report.toString())
                return@withContext false
            }

            val torProfile = if (torBridges.isEmpty()) {
                null
            } else {
                TorBridgeProfile.parse(torBridges.joinToString("\n"))
                    ?: throw IllegalArgumentException("No valid Tor bridge lines were found.")
            }

            if (nodeTags.length() == 0) {
                val profile = checkNotNull(torProfile)
                val config = createTorBridgeConfig(profile)
                val text = config.toString(4)
                File(context.filesDir, "config.json").writeText(text)
                val saved = saveToDownloads(context, "veyra-vpn-config.json", text)
                report.appendLine("${profile.lines.size} Tor bridges added.")
                report.appendLine(
                    if (saved) "فایل کانفیگ ذخیره شد."
                    else "ذخیره در Downloads انجام نشد."
                )
                onStatusUpdate(report.toString())
                return@withContext true
            }

            val config = JSONObject()
            config.put(
                "log",
                JSONObject().put("disabled", false).put("level", "info").put("timestamp", true)
            )

            val outbounds = JSONArray()

            val selectorList = JSONArray()
            selectorList.put("auto")
            for (i in 0 until nodeTags.length()) {
                selectorList.put(nodeTags.getString(i))
            }
            if (torProfile != null) {
                selectorList.put(TorBridgeProfile.DEFAULT_OUTBOUND_TAG)
            }

            val selector = JSONObject()
            selector.put("type", "selector")
            selector.put("tag", "select")
            selector.put("outbounds", selectorList)
            selector.put("default", "auto")
            outbounds.put(selector)

            val auto = JSONObject()
            auto.put("type", "urltest")
            auto.put("tag", "auto")
            val autoCandidates = JSONArray()
            for (i in 0 until nodeTags.length()) autoCandidates.put(nodeTags.getString(i))
            if (torProfile != null) {
                autoCandidates.put(TorBridgeProfile.DEFAULT_OUTBOUND_TAG)
            }
            auto.put("outbounds", autoCandidates)
            auto.put("url", "https://www.gstatic.com/generate_204")
            auto.put("interval", "5m")
            outbounds.put(auto)

            outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
            if (torProfile != null) {
                outbounds.put(
                    JSONObject()
                        .put("type", "socks")
                        .put("tag", TorBridgeProfile.DEFAULT_OUTBOUND_TAG)
                        .put("server", "127.0.0.1")
                        .put("server_port", 9050)
                )
                config.put("tor", torProfile.toJson())
            }

            for (i in 0 until nodes.length()) {
                outbounds.put(nodes.getJSONObject(i))
            }

            if (endpoints.length() > 0) config.put("endpoints", endpoints)

            val fixedRoute = JSONObject()
            fixedRoute.put("final", "select")
            fixedRoute.put("auto_detect_interface", true)
            config.put("route", fixedRoute)
            config.put("outbounds", outbounds)

            addTunAndDns(config)
            if (torProfile != null) configureTorDns(config, "select")

            ConfigNormalizer.normalizeConfig(config)
            val text = config.toString(4)
            File(context.filesDir, "config.json").writeText(text)

            val saved = saveToDownloads(context, "veyra-vpn-config.json", text)
            report.appendLine(
                "مجموع نودها: ${nodeTags.length()} " +
                    "(پروکسی: ${nodes.length()}، WireGuard/AWG: ${endpoints.length()}، " +
                    "Tor bridges: ${torBridges.size})"
            )
            report.appendLine(
                if (saved) "فایل کانفیگ ذخیره شد."
                else "ذخیره در Downloads انجام نشد."
            )
            onStatusUpdate(report.toString())
            true
        } catch (e: Exception) {
            onStatusUpdate("خطا: ${e.localizedMessage}")
            false
        }
    }
}

suspend fun addManualConfig(context: Context, link: String): Result<Unit> {
    return withContext(Dispatchers.IO) {
        try {
            val input = link.trim()
            val argoConfig = parseArgoVpnBridgeBlock(input)
            if (argoConfig != null) {
                val text = argoConfig.toString(4)
                File(context.filesDir, "config.json").writeText(text)
                saveToDownloads(context, "veyra-manual-config.json", text)
                return@withContext Result.success(Unit)
            }
            val torProfile = TorBridgeProfile.parse(input)
            if (torProfile != null) {
                val text = createTorBridgeConfig(torProfile).toString(4)
                File(context.filesDir, "config.json").writeText(text)
                saveToDownloads(context, "veyra-manual-config.json", text)
                return@withContext Result.success(Unit)
            }
            if (input.startsWith("{")) {
                val config = ConfigNormalizer.normalizeConfig(JSONObject(input))
                val outbounds = config.optJSONArray("outbounds") ?: JSONArray().also {
                    config.put("outbounds", it)
                }
                val directOutbound = (0 until outbounds.length())
                    .mapNotNull(outbounds::optJSONObject)
                    .firstOrNull { it.optString("tag") == "direct" }
                if (directOutbound == null) {
                    outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
                } else {
                    require(directOutbound.optString("type") == "direct") {
                        "Outbound tag 'direct' must have type 'direct'"
                    }
                }
                val text = config.toString(4)
                File(context.filesDir, "config.json").writeText(text)
                saveToDownloads(context, "veyra-manual-config.json", text)
                return@withContext Result.success(Unit)
            }

            val manualNodeTag = "manual_node"
            val node = if (isWireGuardConfig(input)) {
                parseWireGuardConfig(input, manualNodeTag)
            } else {
                parseManualProxyLink(input, manualNodeTag)
            }
            node.put("tag", manualNodeTag)

            val config = JSONObject()
            config.put("log", JSONObject().put("disabled", false).put("level", "info").put("timestamp", true))

            val outbounds = JSONArray()
            outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
            if (node.optString("type") == "wireguard") {
                config.put("endpoints", JSONArray().put(node))
            } else {
                outbounds.put(node)
            }

            val fixedRoute = JSONObject()
            fixedRoute.put("final", manualNodeTag)
            fixedRoute.put("auto_detect_interface", true)

            config.put("route", fixedRoute)
            config.put("outbounds", outbounds)

            addTunAndDns(config, dnsDetour = manualNodeTag)

            ConfigNormalizer.normalizeConfig(config)
            val text = config.toString(4)
            File(context.filesDir, "config.json").writeText(text)
            saveToDownloads(context, "veyra-manual-config.json", text)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
