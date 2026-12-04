package com.vpn.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MainDashboardScreen(s: Strings, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var statusOverride by remember { mutableStateOf<String?>(null) }
    var vpnActive by remember {
        mutableStateOf(
            MyVpnService.currentStatus == MyVpnService.STATUS_CONNECTING ||
                MyVpnService.currentStatus == MyVpnService.STATUS_CONNECTED
        )
    }
    var serviceLogs by remember { mutableStateOf(emptyList<String>()) }
    var isLoading by remember { mutableStateOf(false) }
    var showManualDialog by remember { mutableStateOf(false) }
    var manualLink by remember { mutableStateOf("") }
    val configFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                try {
                    val content = withContext(Dispatchers.IO) {
                        val stream = context.contentResolver.openInputStream(uri)
                            ?: throw IllegalArgumentException("Could not open the selected file")
                        stream.use { input ->
                            val output = ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            var totalBytes = 0
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                totalBytes += count
                                require(totalBytes <= 256 * 1024) { "Config file is too large" }
                                output.write(buffer, 0, count)
                            }
                            String(output.toByteArray(), Charsets.UTF_8)
                        }
                    }
                    manualLink = content
                } catch (e: Exception) {
                    val detail = e.localizedMessage?.takeIf(String::isNotBlank) ?: e.toString()
                    Toast.makeText(context, "Config file error: $detail", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    val statusText = statusOverride ?: when (MyVpnService.currentStatus) {
        MyVpnService.STATUS_CONNECTING -> s.waitingVpn
        MyVpnService.STATUS_CONNECTED -> s.vpnConnected
        MyVpnService.STATUS_DISCONNECTED -> s.vpnDisconnected
        else -> s.ready
    }

    DisposableEffect(context, s) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.getStringExtra(MyVpnService.EXTRA_STATUS) == MyVpnService.STATUS_LOG) {
                    val message = intent.getStringExtra(MyVpnService.EXTRA_LOG)
                        ?.takeIf { it.isNotBlank() }
                    if (message != null) {
                        serviceLogs = (listOf(message.takeLast(800)) + serviceLogs).take(8)
                    }
                    return
                }
                when (intent?.getStringExtra(MyVpnService.EXTRA_STATUS)) {
                    MyVpnService.STATUS_CONNECTING -> {
                        vpnActive = true
                        statusOverride = s.waitingVpn
                    }
                    MyVpnService.STATUS_CONNECTED -> {
                        vpnActive = true
                        statusOverride = s.vpnConnected
                    }
                    MyVpnService.STATUS_DISCONNECTED -> {
                        vpnActive = false
                        statusOverride = s.vpnDisconnected
                    }
                    MyVpnService.STATUS_FAILED -> {
                        vpnActive = false
                        statusOverride = intent.getStringExtra(MyVpnService.EXTRA_ERROR)
                            ?.let { "Error: $it" } ?: s.vpnNotDetected
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(MyVpnService.ACTION_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose { context.unregisterReceiver(receiver) }
    }

    fun startVpnService() {
        val serviceIntent = Intent(context, MyVpnService::class.java)
        ContextCompat.startForegroundService(context, serviceIntent)
        statusOverride = s.waitingVpn
    }

    // راه‌انداز درخواست مجوز سیستم‌عامل
    val vpnLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startVpnService()
        } else {
            Toast.makeText(context, "VPN Permission Denied", Toast.LENGTH_SHORT).show()
            statusOverride = "Permission Denied"
        }
    }

    fun triggerVpnConnection() {
        val intent = VpnService.prepare(context)
        if (intent != null) {
            vpnLauncher.launch(intent)
        } else {
            startVpnService()
        }
    }

    fun disconnectVpn() {
        vpnActive = false
        statusOverride = s.vpnDisconnected
        context.startService(
            Intent(context, MyVpnService::class.java).setAction(MyVpnService.ACTION_DISCONNECT)
        )
    }

    // دیالوگ دریافت کانفیگ دستی
    if (showManualDialog) {
        AlertDialog(
            onDismissRequest = { showManualDialog = false },
            title = { Text(s.manualConfig) },
            text = {
                Column {
                    Text(
                        s.manualConfigDescription,
                        fontSize = 14.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = manualLink,
                        onValueChange = { manualLink = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("vless://... or { ... }") },
                        maxLines = 4
                    )
                    TextButton(
                        onClick = { configFileLauncher.launch(arrayOf("*/*")) }
                    ) {
                        Text(s.chooseConfigFile)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (manualLink.isNotBlank()) {
                            isLoading = true
                            showManualDialog = false
                            coroutineScope.launch {
                                val result = addManualConfig(context, manualLink)
                                isLoading = false
                                result.fold(
                                    onSuccess = {
                                        Toast.makeText(context, "Manual config applied!", Toast.LENGTH_SHORT).show()
                                        statusOverride = "Manual Config Active"
                                        triggerVpnConnection()
                                    },
                                    onFailure = { error ->
                                        val detail = error.localizedMessage
                                            ?.takeIf { it.isNotBlank() } ?: error.toString()
                                        statusOverride = "Error: $detail"
                                        Toast.makeText(context, "Manual config error: $detail", Toast.LENGTH_LONG).show()
                                    }
                                )
                                manualLink = ""
                            }
                        }
                    }
                ) {
                    Text(s.saveAndApply)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showManualDialog = false }
                ) {
                    Text(s.cancel)
                }
            }
        )
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    modifier = Modifier.size(52.dp),
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Icon(
                        imageVector = Icons.Filled.Shield,
                        contentDescription = null,
                        modifier = Modifier.padding(13.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Veyra VPN",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = s.brandTagline,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                ) {
                    Icon(imageVector = Icons.Default.Settings, contentDescription = s.settings)
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            ) {
                Column(
                    modifier = Modifier.padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = s.statusLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (serviceLogs.isNotEmpty()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                        Text(
                            text = serviceLogs.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (isLoading) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            Button(
                onClick = {
                    isLoading = true
                    coroutineScope.launch {
                        val success = buildConfig(context) { message ->
                            statusOverride = translateStatus(message)
                        }
                        isLoading = false
                        if (success) {
                            Toast.makeText(context, s.configDone, Toast.LENGTH_SHORT).show()
                            triggerVpnConnection()
                        }
                    }
                },
                enabled = !isLoading,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(58.dp),
                shape = RoundedCornerShape(18.dp)
            ) {
                Icon(imageVector = Icons.Filled.Search, contentDescription = null)
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = s.buildConfig,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Button(
                onClick = { disconnectVpn() },
                enabled = vpnActive,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                )
            ) {
                Icon(imageVector = Icons.Filled.Close, contentDescription = null)
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = s.disconnect,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            OutlinedButton(
                onClick = { showManualDialog = true },
                enabled = !isLoading,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
                shape = RoundedCornerShape(18.dp)
            ) {
                Icon(imageVector = Icons.Filled.Link, contentDescription = null)
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = s.manualConfig,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Text(
                text = s.thirdPartyNotice,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
