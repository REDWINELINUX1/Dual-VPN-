package com.vpn.app

import android.app.Activity
import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.WindowCompat
import kotlinx.coroutines.launch

const val THEME_SYSTEM = 0
const val THEME_LIGHT = 1
const val THEME_DARK = 2

// ذخیره‌ی تنظیمات روی گوشی
class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    val themeMode: Int
        get() = prefs.getInt("theme", THEME_SYSTEM)

    fun setThemeMode(value: Int) {
        prefs.edit()
            .putInt("theme", value)
            .apply()
    }

    val language: String
        get() = prefs.getString("lang", "fa") ?: "fa"

    fun setLanguage(value: String) {
        prefs.edit()
            .putString("lang", value)
            .apply()
    }

    val notificationAsked: Boolean
        get() = prefs.getBoolean("notif_asked", false)

    fun setNotificationAsked(value: Boolean) {
        prefs.edit()
            .putBoolean("notif_asked", value)
            .apply()
    }
}

// متن‌های برنامه به دو زبان
class Strings(
    val ready: String,
    val statusLabel: String,
    val buildConfig: String,
    val brandTagline: String,
    val thirdPartyNotice: String,
    val waitingVpn: String,
    val vpnConnected: String,
    val vpnDisconnected: String,
    val disconnect: String,
    val vpnNotDetected: String,
    val configDone: String,
    val manualConfig: String,
    val manualConfigDescription: String,
    val chooseConfigFile: String,
    val saveAndApply: String,
    val cancel: String,
    val settings: String,
    val back: String,
    val theme: String,
    val themeSystem: String,
    val themeLight: String,
    val themeDark: String,
    val language: String,
    val notifications: String,
    val notifOn: String,
    val notifOff: String,
    val notifRequest: String,
    val notifOpenSettings: String,
    val syncSources: String,
    val syncSourcesDescription: String,
    val saveSources: String,
    val syncNow: String,
    val syncStatus: String,
    val syncing: String
)

val StringsFa = Strings(
    ready = "آماده اتصال",
    statusLabel = "وضعیت اتصال",
    buildConfig = "جست‌وجوی سرورهای عمومی",
    brandTagline = "اتصال با سرورهای عمومی یا شخصی",
    thirdPartyNotice = "سرورها متعلق به ارائه‌دهندگان مستقل هستند. پیش از اتصال، حریم خصوصی و دسترس‌پذیری آن‌ها را بررسی کنید.",
    waitingVpn = "منتظر برقراری اتصال VPN...",
    vpnConnected = "اتصال VPN برقرار شد",
    vpnDisconnected = "اتصال VPN قطع شد",
    disconnect = "قطع اتصال",
    vpnNotDetected = "اتصال VPN تشخیص داده نشد",
    configDone = "فایل تنظیمات با موفقیت ساخته شد!",
    manualConfig = "افزودن تنظیمات دستی",
    manualConfigDescription = "پیوند پروکسی، تنظیمات WireGuard یا AmneziaWG، JSON کامل sing-box، بلوک ARGO VPN BRIDGE یا خطوط Bridge تور را وارد کنید:",
    chooseConfigFile = "انتخاب فایل WireGuard/AWG",
    saveAndApply = "ذخیره و اعمال",
    cancel = "لغو",
    settings = "تنظیمات",
    back = "بازگشت",
    theme = "ظاهر برنامه",
    themeSystem = "مطابق سیستم",
    themeLight = "روشن",
    themeDark = "تاریک",
    language = "زبان",
    notifications = "اعلان‌ها",
    notifOn = "اعلان‌ها فعال است",
    notifOff = "اعلان‌ها غیرفعال است",
    notifRequest = "درخواست اجازه‌ی اعلان",
    notifOpenSettings = "باز کردن تنظیمات اعلان سیستم",
    syncSources = "منابع همگام‌سازی",
    syncSourcesDescription = "در هر خط یک نشانی HTTPS قرار دهید؛ برای فید عمومی تلگرام از t.me/s/channel استفاده کنید. همگام‌سازی روزانه است و تنظیم جدید در اتصال بعدی استفاده می‌شود.",
    saveSources = "ذخیره منابع",
    syncNow = "همگام‌سازی اکنون",
    syncStatus = "وضعیت همگام‌سازی",
    syncing = "در حال همگام‌سازی..."
)

val StringsEn = Strings(
    ready = "Ready to connect",
    statusLabel = "Connection status",
    buildConfig = "Find community servers",
    brandTagline = "Connect with community or personal servers",
    thirdPartyNotice = "Servers are operated by independent providers. Review their privacy practices and availability before connecting.",
    waitingVpn = "Waiting for VPN connection...",
    vpnConnected = "VPN connected",
    vpnDisconnected = "VPN disconnected",
    disconnect = "Disconnect",
    vpnNotDetected = "VPN connection not detected",
    configDone = "Config file created successfully!",
    manualConfig = "Add a server configuration",
    manualConfigDescription = "Paste a proxy link, WireGuard/AmneziaWG config, full sing-box JSON, ARGO VPN BRIDGE BLOCK, or Tor Bridge lines (standard, obfs4, or webtunnel):",
    chooseConfigFile = "Choose WireGuard/AWG file",
    saveAndApply = "Save and apply",
    cancel = "Cancel",
    settings = "Settings",
    back = "Back",
    theme = "Appearance",
    themeSystem = "Follow system",
    themeLight = "Light",
    themeDark = "Dark",
    language = "Language",
    notifications = "Notifications",
    notifOn = "Notifications are on",
    notifOff = "Notifications are off",
    notifRequest = "Allow notifications",
    notifOpenSettings = "Open system notification settings",
    syncSources = "Sync sources",
    syncSourcesDescription = "Enter one HTTPS URL per line. For a public Telegram feed, use t.me/s/channel. Sources sync daily; updates are used on the next VPN connection.",
    saveSources = "Save sources",
    syncNow = "Sync now",
    syncStatus = "Sync status",
    syncing = "Syncing..."
)

fun stringsFor(lang: String): Strings = if (lang == "en") StringsEn else StringsFa

// آیا اعلان‌ها برای این برنامه روشن است؟ (روی همه‌ی نسخه‌های اندروید جواب می‌دهد)
fun isNotificationAllowed(context: Context): Boolean {
    return NotificationManagerCompat.from(context).areNotificationsEnabled()
}

fun openNotificationSettings(context: Context) {
    try {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    } catch (e: Exception) {
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:" + context.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(fallback)
    }
}

@Composable
private fun OptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = label)
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            content()
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

@Composable
fun SettingsScreen(
    s: Strings,
    themeMode: Int,
    onThemeChange: (Int) -> Unit,
    lang: String,
    onLangChange: (String) -> Unit,
    resumeTick: Int,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    BackHandler(onBack = onBack)

    var notifAllowed by remember(resumeTick) { mutableStateOf(isNotificationAllowed(context)) }
    var syncSources by remember { mutableStateOf(ConfigSyncManager.savedSources(context).joinToString("\n")) }
    var syncStatus by remember(resumeTick) { mutableStateOf(ConfigSyncManager.lastStatus(context)) }
    var syncRunning by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notifAllowed = granted || isNotificationAllowed(context)
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text(text = s.back) }
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = s.settings,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
            }

            SettingsGroup(s.theme) {
                OptionRow(s.themeSystem, themeMode == THEME_SYSTEM) {
                    onThemeChange(THEME_SYSTEM)
                }
                OptionRow(s.themeLight, themeMode == THEME_LIGHT) {
                    onThemeChange(THEME_LIGHT)
                }
                OptionRow(s.themeDark, themeMode == THEME_DARK) {
                    onThemeChange(THEME_DARK)
                }
            }

            SettingsGroup(s.language) {
                OptionRow("فارسی", lang == "fa") { onLangChange("fa") }
                OptionRow("English", lang == "en") { onLangChange("en") }
            }

            SettingsGroup(s.syncSources) {
                Text(
                    text = s.syncSourcesDescription,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = syncSources,
                    onValueChange = { syncSources = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 8,
                    placeholder = { Text("https://example.com/subscription\nhttps://t.me/s/channel") }
                )
                if (syncStatus.isNotBlank()) {
                    Text(
                        text = "${s.syncStatus}: $syncStatus",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(
                    onClick = {
                        try {
                            val sources = ConfigSyncManager.saveSources(context, syncSources)
                            syncSources = sources.joinToString("\n")
                            syncStatus = if (sources.isEmpty()) {
                                "No sources configured."
                            } else {
                                "Sources saved. Daily sync enabled."
                            }
                        } catch (error: Exception) {
                            syncStatus = error.localizedMessage ?: error.toString()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !syncRunning
                ) {
                    Text(s.saveSources)
                }
                Button(
                    onClick = {
                        try {
                            ConfigSyncManager.saveSources(context, syncSources)
                            syncRunning = true
                            coroutineScope.launch {
                                val result = ConfigSyncManager.sync(context)
                                syncRunning = false
                                syncStatus = ConfigSyncManager.lastStatus(context)
                                result.exceptionOrNull()?.let { error ->
                                    syncStatus = error.localizedMessage ?: error.toString()
                                }
                            }
                        } catch (error: Exception) {
                            syncStatus = error.localizedMessage ?: error.toString()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !syncRunning
                ) {
                    Text(if (syncRunning) s.syncing else s.syncNow)
                }
            }

            SettingsGroup(s.notifications) {
                Text(
                    text = if (notifAllowed) s.notifOn else s.notifOff,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!notifAllowed) {
                    Button(
                        onClick = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                openNotificationSettings(context)
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = s.notifRequest)
                    }
                }
                OutlinedButton(
                    onClick = { openNotificationSettings(context) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(text = s.notifOpenSettings)
                }
            }
        }
    }
}

// ریشه‌ی برنامه: تم، زبان، جهت صفحه، رفت‌وبرگشت بین صفحه‌ها و درخواست اجازه‌ی اعلان در اولین اجرا
@Composable
fun AppRoot(resumeTick: Int) {
    val context = LocalContext.current
    val store = remember { SettingsStore(context) }
    var themeMode by remember { mutableStateOf(store.themeMode) }
    var lang by remember { mutableStateOf(store.language) }
    var showSettings by remember { mutableStateOf(false) }
    val s = stringsFor(lang)

    val firstLaunchLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !store.notificationAsked &&
            !isNotificationAllowed(context)
        ) {
            store.setNotificationAsked(true)
            firstLaunchLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val dark = when (themeMode) {
        THEME_LIGHT -> false
        THEME_DARK -> true
        else -> isSystemInDarkTheme()
    }
    val direction = if (lang == "en") LayoutDirection.Ltr else LayoutDirection.Rtl
    val activity = context as? Activity
    SideEffect {
        activity?.window?.let { window ->
            val systemBarColor = if (dark) Color(0xFF0B1220) else Color(0xFFF5F7FB)
            window.statusBarColor = systemBarColor.toArgb()
            window.navigationBarColor = systemBarColor.toArgb()
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }

    val colors = if (dark) {
        darkColorScheme(
            primary = Color(0xFF9BAEFF),
            onPrimary = Color(0xFF15234F),
            primaryContainer = Color(0xFF253665),
            onPrimaryContainer = Color(0xFFDCE2FF),
            secondary = Color(0xFF5DE1CE),
            onSecondary = Color(0xFF003731),
            secondaryContainer = Color(0xFF14534C),
            onSecondaryContainer = Color(0xFFB5F2E8),
            background = Color(0xFF0B1220),
            onBackground = Color(0xFFE7ECF5),
            surface = Color(0xFF111B2E),
            onSurface = Color(0xFFE7ECF5),
            surfaceVariant = Color(0xFF202C40),
            onSurfaceVariant = Color(0xFFBBC6D8),
            outline = Color(0xFF53627A),
            error = Color(0xFFFFB4AB)
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF315CFA),
            onPrimary = Color(0xFFFFFFFF),
            primaryContainer = Color(0xFFE4EAFE),
            onPrimaryContainer = Color(0xFF15234F),
            secondary = Color(0xFF087F73),
            onSecondary = Color(0xFFFFFFFF),
            secondaryContainer = Color(0xFFD5F5EF),
            onSecondaryContainer = Color(0xFF073B35),
            background = Color(0xFFF5F7FB),
            onBackground = Color(0xFF182234),
            surface = Color(0xFFFFFFFF),
            onSurface = Color(0xFF182234),
            surfaceVariant = Color(0xFFEAEEF5),
            onSurfaceVariant = Color(0xFF505D70),
            outline = Color(0xFF8995A7),
            error = Color(0xFFBA1A1A)
        )
    }

    MaterialTheme(colorScheme = colors) {
        CompositionLocalProvider(LocalLayoutDirection provides direction) {
            if (showSettings) {
                SettingsScreen(
                    s = s,
                    themeMode = themeMode,
                    onThemeChange = {
                        themeMode = it
                        store.setThemeMode(it)
                    },
                    lang = lang,
                    onLangChange = {
                        lang = it
                        store.setLanguage(it)
                    },
                    resumeTick = resumeTick,
                    onBack = { showSettings = false }
                )
            } else {
                MainDashboardScreen(s = s, onOpenSettings = { showSettings = true })
            }
        }
    }
}
