package com.vpn.app

import android.content.Context
import android.text.Html
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.concurrent.TimeUnit

class ConfigSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val result = ConfigSyncManager.sync(applicationContext)
        return if (result.isSuccess) Result.success() else Result.retry()
    }
}

internal object ConfigSyncWork {
    private const val PERIODIC_WORK = "config-bridge-sync-daily"

    fun updateSchedule(context: Context, sources: List<String>) {
        val workManager = WorkManager.getInstance(context)
        if (sources.isEmpty()) {
            workManager.cancelUniquePeriodicWork(PERIODIC_WORK)
            return
        }
        val request = PeriodicWorkRequestBuilder<ConfigSyncWorker>(24, TimeUnit.HOURS)
            .setConstraints(networkConstraints())
            .build()
        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    fun ensureScheduled(context: Context) {
        updateSchedule(context, ConfigSyncManager.savedSources(context))
    }

    private fun networkConstraints() = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()
}

internal object ConfigSyncManager {
    private const val PREFS = "config_sync"
    private const val SOURCES_KEY = "sources"
    private const val STATUS_KEY = "last_status"
    private const val MAX_SOURCES = 20
    private const val MAX_RESPONSE_BYTES = 1024 * 1024
    private const val MAX_NODES = 100
    private const val MAX_BRIDGES = 50

    fun savedSources(context: Context): List<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(SOURCES_KEY, "")
            .orEmpty()
            .lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toList()

    fun saveSources(context: Context, rawSources: String): List<String> {
        val sources = rawSources.lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .toList()
        require(sources.size <= MAX_SOURCES) {
            "Add no more than $MAX_SOURCES sync sources."
        }
        sources.forEach(::validateSource)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(SOURCES_KEY, sources.joinToString("\n"))
            .apply()
        ConfigSyncWork.updateSchedule(context, sources)
        return sources
    }

    fun lastStatus(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(STATUS_KEY, "")
            .orEmpty()

    suspend fun sync(context: Context): kotlin.Result<Int> = withContext(Dispatchers.IO) {
        try {
            val sources = savedSources(context)
            require(sources.isNotEmpty()) { "Add at least one HTTPS sync source first." }

            val nodes = mutableListOf<JSONObject>()
            val endpoints = mutableListOf<JSONObject>()
            val bridges = linkedSetOf<String>()
            val completeConfigs = mutableListOf<JSONObject>()
            val errors = mutableListOf<String>()
            val seenNodes = mutableSetOf<String>()
            var invalidWireGuardConfigs = 0

            sources.forEachIndexed { index, source ->
                try {
                    validateSource(source)
                    val content = fetch(source)
                    val telegramFeed = isTelegramFeed(source)
                    val text = Html.fromHtml(content, Html.FROM_HTML_MODE_LEGACY).toString().trim()
                    val argo = parseArgoVpnBridgeBlock(text)
                    if (argo != null) {
                        completeConfigs += ConfigNormalizer.normalizeConfig(argo)
                        return@forEachIndexed
                    }

                    val candidate = decodeSubscription(text, telegramFeed)
                    if (candidate.trimStart().startsWith("{")) {
                        completeConfigs += ConfigNormalizer.normalizeConfig(JSONObject(candidate))
                        return@forEachIndexed
                    }

                    val links = extractLinks(candidate)
                    var sourceHasSupportedContent = false
                    links.forEach { link ->
                        if (nodes.size + endpoints.size >= MAX_NODES) return@forEach
                        val tag = "sync-${index + 1}-${nodes.size + endpoints.size + 1}"
                        val node = parseProxyLink(link, tag) ?: return@forEach
                        sourceHasSupportedContent = true
                        if (seenNodes.add(nodeIdentity(node))) nodes += node
                    }

                    extractWireGuardConfigs(candidate).forEach { profile ->
                        if (nodes.size + endpoints.size >= MAX_NODES) return@forEach
                        val tag = "sync-${index + 1}-${nodes.size + endpoints.size + 1}"
                        val endpoint = try {
                            parseWireGuardConfig(profile, tag)
                        } catch (_: IllegalArgumentException) {
                            invalidWireGuardConfigs++
                            return@forEach
                        }
                        sourceHasSupportedContent = true
                        if (seenNodes.add(nodeIdentity(endpoint))) endpoints += endpoint
                    }

                    extractTorBridgeLines(candidate).forEach { line ->
                        sourceHasSupportedContent = true
                        if (bridges.size < MAX_BRIDGES) bridges += line
                    }

                    if (!sourceHasSupportedContent) {
                        throw IllegalArgumentException("No supported config, proxy link, or bridge was found.")
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    errors += "${sourceLabel(source)}: ${error.message ?: error.javaClass.simpleName}"
                }
            }

            val config = when {
                completeConfigs.size > 1 ->
                    throw IllegalArgumentException(
                        "Multiple full sing-box/ARGO configs cannot be merged. Keep one full-config source."
                    )

                completeConfigs.size == 1 && (nodes.isNotEmpty() || endpoints.isNotEmpty() || bridges.isNotEmpty()) ->
                    throw IllegalArgumentException(
                        "A full sing-box/ARGO config cannot be mixed with proxy or bridge line sources."
                    )

                completeConfigs.size == 1 -> completeConfigs.single()

                nodes.isNotEmpty() || endpoints.isNotEmpty() || bridges.isNotEmpty() ->
                    createConfig(nodes, endpoints, bridges.toList())

                else -> {
                    val details = errors.take(3).joinToString("; ")
                    throw IllegalArgumentException(
                        "No usable configuration was fetched." +
                            if (details.isNotBlank()) " $details" else ""
                    )
                }
            }

            val normalized = ConfigNormalizer.normalizeConfig(config)
            val output = normalized.toString(4)
            writeConfigAtomically(context, output)

            val failedCount = errors.size
            val message = buildString {
                append("Sync complete: ${nodes.size + endpoints.size} nodes, ${bridges.size} bridges.")
                if (completeConfigs.isNotEmpty()) append(" Full sing-box/ARGO config refreshed.")
                if (failedCount > 0) append(" $failedCount source(s) failed.")
                if (invalidWireGuardConfigs > 0) {
                    append(" $invalidWireGuardConfigs invalid WireGuard profile(s) skipped.")
                }
                errors.firstOrNull()?.let { append(" First source error: $it") }
            }
            saveStatus(context, message)
            kotlin.Result.success(nodes.size + endpoints.size + bridges.size)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val message = "Sync failed: ${error.message ?: error.javaClass.simpleName}"
            saveStatus(context, message)
            kotlin.Result.failure(error)
        }
    }

    private fun createConfig(
        nodes: List<JSONObject>,
        endpoints: List<JSONObject>,
        bridgeLines: List<String>
    ): JSONObject {
        val torProfile = bridgeLines.takeIf { it.isNotEmpty() }
            ?.let { TorBridgeProfile.parse(it.joinToString("\n")) }
        if (nodes.isEmpty() && endpoints.isEmpty()) {
            return createTorBridgeConfig(
                checkNotNull(torProfile) { "No usable proxy nodes or Tor bridges were found." }
            )
        }

        val tags = JSONArray()
        nodes.forEach { tags.put(it.getString("tag")) }
        endpoints.forEach { tags.put(it.getString("tag")) }
        val outbounds = JSONArray()
        val selectableTags = JSONArray().put("auto")
        for (index in 0 until tags.length()) selectableTags.put(tags.getString(index))
        val automaticTags = JSONArray()
        for (index in 0 until tags.length()) automaticTags.put(tags.getString(index))

        if (torProfile != null) {
            selectableTags.put(TorBridgeProfile.DEFAULT_OUTBOUND_TAG)
            automaticTags.put(TorBridgeProfile.DEFAULT_OUTBOUND_TAG)
        }
        outbounds.put(
            JSONObject()
                .put("type", "selector")
                .put("tag", "select")
                .put("outbounds", selectableTags)
                .put("default", "auto")
        )
        outbounds.put(
            JSONObject()
                .put("type", "urltest")
                .put("tag", "auto")
                .put("outbounds", automaticTags)
                .put("url", "https://www.gstatic.com/generate_204")
                .put("interval", "5m")
        )
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        if (torProfile != null) {
            outbounds.put(
                JSONObject()
                    .put("type", "socks")
                    .put("tag", TorBridgeProfile.DEFAULT_OUTBOUND_TAG)
                    .put("server", "127.0.0.1")
                    .put("server_port", 9050)
            )
        }
        nodes.forEach(outbounds::put)

        val config = JSONObject()
            .put(
                "log",
                JSONObject().put("disabled", false).put("level", "info").put("timestamp", true)
            )
            .put("outbounds", outbounds)
            .put(
                "route",
                JSONObject()
                    .put("final", "select")
                    .put("auto_detect_interface", true)
            )
        if (endpoints.isNotEmpty()) {
            config.put(
                "endpoints",
                JSONArray().also { array -> endpoints.forEach(array::put) }
            )
        }
        if (torProfile != null) {
            config.put("tor", torProfile.toJson())
        }
        addTunAndDns(config)
        if (torProfile != null) configureTorDns(config, "select")
        return config
    }

    private fun decodeSubscription(text: String, isTelegramFeed: Boolean): String {
        if (isTelegramFeed || text.startsWith("{") || text.contains("BEGIN ARGO VPN BRIDGE BLOCK", true)) {
            return text
        }
        val compact = text.filterNot { it.isWhitespace() }
        if (compact.isEmpty() || compact.length > MAX_RESPONSE_BYTES * 2) return text
        val decoded = runCatching {
            val normalized = compact.replace('-', '+').replace('_', '/')
            val padded = normalized.padEnd((normalized.length + 3) / 4 * 4, '=')
            String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
        }.getOrNull() ?: return text
        return decoded.takeIf {
            it.contains("://") ||
                it.trimStart().startsWith("{") ||
                it.contains("Bridge ", ignoreCase = true) ||
                it.contains("[Interface]", ignoreCase = true) ||
                it.contains("BEGIN ARGO VPN BRIDGE BLOCK", ignoreCase = true)
        } ?: text
    }

    private fun fetch(source: String): String {
        var current = URI(source)
        repeat(6) { attempt ->
            require(
                current.scheme.equals("https", ignoreCase = true) &&
                    !current.host.isNullOrBlank() &&
                    current.userInfo == null &&
                    current.fragment == null
            ) {
                "Only credential-free HTTPS sync sources and redirects are allowed."
            }
            val connection = URL(current.toString()).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("User-Agent", "VeyraVPN/1.0 (Android)")
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    require(attempt < 5) { "Too many redirects." }
                    val location = connection.getHeaderField("Location")
                        ?: throw IllegalArgumentException("Redirect response has no Location.")
                    current = current.resolve(location)
                    return@repeat
                }
                require(code in 200..299) { "HTTP $code while fetching source." }
                val length = connection.getHeaderFieldLong("Content-Length", -1)
                require(length <= MAX_RESPONSE_BYTES) { "Remote source is larger than 1 MiB." }
                val bytes = connection.inputStream.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(output.size() + count <= MAX_RESPONSE_BYTES) {
                            "Remote source is larger than 1 MiB."
                        }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                return Charsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString()
            } finally {
                connection.disconnect()
            }
        }
        throw IllegalArgumentException("Could not follow the source redirect.")
    }

    private fun validateSource(source: String) {
        require(source.length <= 2048) { "A sync source URL is too long." }
        val uri = try {
            URI(source)
        } catch (error: Exception) {
            throw IllegalArgumentException("Invalid sync source URL: $source", error)
        }
        require(
            uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null &&
                uri.fragment == null
        ) { "Sync sources must be HTTPS URLs without embedded credentials or fragments." }
        if (uri.host.equals("t.me", ignoreCase = true) || uri.host.equals("www.t.me", true)) {
            require(Regex("""^/s/[A-Za-z0-9_]+/?$""").matches(uri.path)) {
                "Public Telegram sources must use https://t.me/s/<channel>."
            }
        }
    }

    private fun isTelegramFeed(source: String): Boolean {
        val uri = URI(source)
        return (uri.host.equals("t.me", true) || uri.host.equals("www.t.me", true)) &&
            uri.path.startsWith("/s/")
    }

    private fun sourceLabel(source: String): String =
        runCatching { URI(source).host }.getOrNull() ?: "source"

    private fun writeConfigAtomically(context: Context, content: String) {
        val destination = context.filesDir.resolve("config.json")
        val temporary = context.filesDir.resolve("config.json.sync.tmp")
        try {
            temporary.writeText(content, Charsets.UTF_8)
            try {
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun saveStatus(context: Context, status: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(STATUS_KEY, status.take(1000))
            .apply()
    }
}
