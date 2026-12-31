package app.tether.ui

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.tether.R
import app.tether.TetherApp
import app.tether.helper.MicPath
import app.tether.link.LinkService
import app.tether.ui.compose.PulsingStatusDot
import app.tether.ui.compose.SimCard
import app.tether.ui.compose.SimChevron
import app.tether.ui.compose.SimChip
import app.tether.ui.compose.SimIconBadge
import app.tether.ui.compose.SimLinkTheme
import app.tether.ui.compose.SimPrimaryButton
import app.tether.ui.compose.SimRow
import app.tether.ui.compose.SimSecondaryButton
import app.tether.ui.compose.SimSectionHeader
import app.tether.ui.compose.SimTopBar
import app.tether.ui.compose.UiTone
import app.tether.ui.compose.toneColor
import app.tether.update.UpdateUi

/**
 * Home & guided onboarding screen in Jetpack Compose + Material 3.
 * Preserves the full step-by-step setup wizard, live hotspot/BLE transport status,
 * Dual-SIM + battery telemetry, audio helper warnings, and quick navigation.
 */
class MainActivity : ComponentActivity() {
    private lateinit var app: TetherApp
    private var dialerRequestMessage by mutableStateOf<Int?>(null)
    private var tick by mutableIntStateOf(0)
    private val updater by lazy { SharedActions.updater(this) }

    private val refreshListener: () -> Unit = { runOnUiThread { tick++ } }

    private val perms = (
        (if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE) else emptyList()) +
            (if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()) +
            listOf(
                Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS,
                Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS, Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS, Manifest.permission.CALL_PHONE,
                Manifest.permission.ANSWER_PHONE_CALLS,
            )
        ).toTypedArray()

    private class Step(
        val icon: ImageVector,
        val title: String,
        val body: String,
        val action: String,
        val done: Boolean,
        val extra: String? = null,
        val isWifiStep: Boolean = false,
        val run: () -> Unit,
    )

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(Language.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as TetherApp
        if (missingPerms().isEmpty()) LinkService.start(this) else requestPermissions(missingPerms(), 1)
        setContent {
            SimLinkTheme {
                val _t = tick
                MainScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.hub.addListener(refreshListener)
        updater.addListener(refreshListener)
        updater.maybeCheckDaily()
        tick++
    }

    override fun onPause() {
        app.hub.removeListener(refreshListener)
        updater.removeListener(refreshListener)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        LinkService.start(this)
        tick++
    }

    private fun missingPerms() = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()

    private var later: Boolean
        get() = app.prefs.getBoolean(PREF_SETUP_LATER, false)
        set(v) {
            app.prefs.edit().putBoolean(PREF_SETUP_LATER, v).apply()
            tick++
        }

    private fun steps(): List<Step> {
        val pm = getSystemService(PowerManager::class.java)
        val audioStep = if (Build.VERSION.SDK_INT >= 30) {
            Step(
                icon = Icons.Rounded.Wifi,
                title = getString(R.string.ui_step_audio_title),
                body = getString(R.string.ui_step_audio_body),
                action = getString(R.string.ui_step_audio_action),
                done = SharedActions.wirelessSetupCompleted(app),
                extra = getString(R.string.ui_step_audio_extra),
                isWifiStep = true,
                run = { SharedActions.startWirelessDebuggingPairing(this) },
            )
        } else {
            Step(
                icon = Icons.Rounded.Lan,
                title = getString(R.string.ui_step_audio_title),
                body = getString(R.string.adb_tcp_howto),
                action = getString(R.string.action_enable),
                done = SharedActions.tcpDebuggingOn(app) && app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED,
                run = { SharedActions.enableTcpAdb(this, app) { tick++ } },
            )
        }
        return listOf(
            Step(
                icon = Icons.Rounded.VerifiedUser,
                title = getString(R.string.ui_step_perms_title),
                body = getString(R.string.ui_step_perms_body),
                action = getString(R.string.ui_allow),
                done = missingPerms().isEmpty(),
                run = { requestPermissions(missingPerms(), 1) },
            ),
            Step(
                icon = Icons.Rounded.Call,
                title = getString(R.string.ui_step_dialer_title),
                body = getString(R.string.ui_step_dialer_body),
                action = getString(R.string.ui_set_default),
                done = app.sims.isDialer(),
                run = { requestDialerRole() },
            ),
            Step(
                icon = Icons.Rounded.BatteryChargingFull,
                title = getString(R.string.ui_step_battery_title),
                body = getString(R.string.ui_step_battery_body),
                action = getString(R.string.ui_allow),
                done = pm.isIgnoringBatteryOptimizations(packageName),
                run = {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                },
            ),
            *(if (Build.VERSION.SDK_INT >= 34) {
                arrayOf(
                    Step(
                        icon = Icons.Rounded.Call,
                        title = getString(R.string.step_full_screen),
                        body = getString(R.string.help_full_screen),
                        action = getString(R.string.ui_allow),
                        done = getSystemService(NotificationManager::class.java).canUseFullScreenIntent(),
                        run = {
                            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName"))) }
                        },
                    ),
                )
            } else emptyArray()),
            audioStep,
            Step(
                icon = Icons.Rounded.QrCode2,
                title = getString(R.string.ui_step_pair_title),
                body = getString(R.string.ui_step_pair_body),
                action = getString(R.string.ui_show_code),
                done = app.keys.isPaired,
                run = { startActivity(Intent(this, PairActivity::class.java)) },
            ),
        )
    }

    @Composable
    private fun MainScreen() {
        if (tick < 0) return
        val steps = steps()
        val next = steps.indexOfFirst { !it.done }
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .background(colorResource(R.color.background))
                .statusBarsPadding()
                .navigationBarsPadding(),
            color = colorResource(R.color.background),
        ) {
            if (next >= 0 && !later) {
                SetupView(steps, next)
            } else {
                HomeView(steps.count { !it.done })
            }
        }
    }

    @Composable
    private fun SetupView(steps: List<Step>, next: Int) {
        val current = steps[next]
        Column(modifier = Modifier.fillMaxSize()) {
            SimTopBar(title = getString(R.string.app_name)) {
                IconButton(onClick = { startActivity(Intent(this@MainActivity, DialerActivity::class.java)) }) {
                    Icon(Icons.Rounded.Dialpad, contentDescription = getString(R.string.main_phone), tint = colorResource(R.color.muted))
                }
                IconButton(onClick = { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }) {
                    Icon(Icons.Rounded.Settings, contentDescription = getString(R.string.ui_settings), tint = colorResource(R.color.muted))
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    steps.forEachIndexed { i, s ->
                        val color = when {
                            s.done -> colorResource(R.color.ok)
                            i == next -> colorResource(R.color.accent)
                            else -> colorResource(R.color.surface_elevated)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(5.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(color),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = getString(R.string.ui_step_of, next + 1, steps.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = colorResource(R.color.muted),
                )
                Spacer(Modifier.height(20.dp))

                SimCard(tone = UiTone.ACCENT) {
                    SimIconBadge(icon = current.icon, tone = UiTone.ACCENT, size = 56.dp, iconSize = 28.dp)
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = current.title,
                        style = MaterialTheme.typography.headlineMedium,
                        color = colorResource(R.color.text),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = current.body,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colorResource(R.color.muted),
                    )
                    current.extra?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(text = it, style = MaterialTheme.typography.bodySmall, color = colorResource(R.color.muted))
                    }
                    if (next == 1 && !app.sims.isDialer()) {
                        dialerRequestMessage?.let { msg ->
                            Spacer(Modifier.height(8.dp))
                            Text(text = getString(msg), style = MaterialTheme.typography.bodySmall, color = colorResource(R.color.warn))
                        }
                    }
                    if (current.isWifiStep) {
                        Spacer(Modifier.height(6.dp))
                        TextButton(
                            onClick = { SharedActions.enableTcpAdb(this@MainActivity, app) { tick++ } },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = getString(R.string.ui_use_tcp),
                                style = MaterialTheme.typography.labelMedium,
                                color = colorResource(R.color.accent),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                SimCard {
                    steps.forEachIndexed { i, st ->
                        val tone = when {
                            st.done -> UiTone.OK
                            i == next -> UiTone.ACCENT
                            else -> UiTone.NEUTRAL
                        }
                        SimRow(
                            icon = if (st.done) Icons.Rounded.Check else st.icon,
                            tone = tone,
                            title = st.title,
                            showDividerAbove = i > 0,
                            trailing = if (i == next) {
                                {
                                    Text(
                                        text = getString(R.string.ui_now),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colorResource(R.color.accent),
                                    )
                                }
                            } else null,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TextButton(onClick = { SharedActions.openWeb(this@MainActivity, SharedActions.SETUP_GUIDE) }) {
                        Text(getString(R.string.ui_setup_guide), color = colorResource(R.color.accent))
                    }
                }
                Spacer(Modifier.height(16.dp))
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                SimPrimaryButton(text = current.action, onClick = current.run)
                SimSecondaryButton(text = getString(R.string.ui_later)) { later = true }
            }
        }
    }

    @Composable
    private fun HomeView(left: Int) {
        val svc = LinkService.running
        val conn = app.hub.conn
        val linked = conn?.isUp == true
        val helperUp = SharedActions.helperRunning(app)
        val ready = linked && helperUp
        val wifiEp = svc?.wifiPeripheral?.primaryEndpoint()

        Column(modifier = Modifier.fillMaxSize()) {
            SimTopBar(title = getString(R.string.app_name)) {
                IconButton(onClick = { startActivity(Intent(this@MainActivity, HelpActivity::class.java)) }) {
                    Icon(Icons.Rounded.HelpOutline, contentDescription = getString(R.string.ui_help), tint = colorResource(R.color.muted))
                }
                IconButton(onClick = { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }) {
                    Icon(Icons.Rounded.Settings, contentDescription = getString(R.string.ui_settings), tint = colorResource(R.color.muted))
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (svc?.peripheral?.enabled == false) {
                    WarningCard(
                        icon = Icons.Rounded.BluetoothDisabled,
                        title = getString(R.string.ui_bt_off_title),
                        body = getString(R.string.ui_bt_off_body),
                        action = getString(R.string.ui_open_settings),
                        onAction = { runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } },
                    )
                }
                if (SharedActions.wirelessSetupCompleted(app) && !SharedActions.wirelessDebuggingDone(app) && !SharedActions.tcpDebuggingOn(app)) {
                    WarningCard(
                        icon = Icons.Rounded.Wifi,
                        title = getString(R.string.step_adb),
                        body = getString(R.string.adb_revoked),
                        action = getString(R.string.ui_pair_again),
                        onAction = { SharedActions.startWirelessDebuggingPairing(this@MainActivity) },
                    )
                }
                for (p in SharedActions.audioProblems(this@MainActivity, app) { tick++ }) {
                    val ic = when (p.key) {
                        "needsWifi" -> Icons.Rounded.Wifi
                        "unavailable", "blocked", "wifi" -> Icons.Rounded.MicOff
                        else -> Icons.Rounded.WarningAmber
                    }
                    WarningCard(icon = ic, title = p.title, body = p.body, action = p.action, onAction = p.onAction)
                }

                // Hero Connection Status Card
                val heroTone = if (linked) UiTone.OK else if (app.keys.isPaired) UiTone.ACCENT else UiTone.WARN
                val names = app.keys.centrals().filter { c -> app.hub.targets().any { it.peerKey.contentEquals(c.key) } }.joinToString { it.name }
                val statusTitle = getString(
                    when {
                        ready -> R.string.ui_ready
                        linked -> R.string.ui_linked
                        app.keys.isPaired -> R.string.ui_waiting
                        else -> R.string.state_unpaired
                    },
                )
                val statusSub = when {
                    linked -> getString(
                        R.string.ui_linked_sub,
                        names.ifEmpty { "–" },
                        if (conn!!.transport.label == "wifi") getString(R.string.ui_transport_wifi) else conn.transport.label,
                    )
                    app.keys.isPaired -> getString(R.string.ui_waiting_sub)
                    else -> getString(R.string.ui_unpaired_sub)
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    color = colorResource(R.color.surface),
                    border = androidx.compose.foundation.BorderStroke(1.dp, toneColor(heroTone).copy(alpha = if (linked) 0.45f else 0.25f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        toneColor(heroTone).copy(alpha = 0.14f),
                                        colorResource(R.color.surface),
                                    ),
                                ),
                            )
                            .padding(18.dp),
                    ) {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                SimIconBadge(
                                    icon = when {
                                        ready -> Icons.Rounded.CheckCircle
                                        linked -> Icons.Rounded.Link
                                        else -> Icons.Rounded.Smartphone
                                    },
                                    tone = heroTone,
                                    size = 48.dp,
                                    iconSize = 24.dp,
                                )
                                Spacer(Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        PulsingStatusDot(active = linked || app.keys.isPaired, tone = heroTone)
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = statusTitle,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = colorResource(R.color.text),
                                        )
                                    }
                                    Spacer(Modifier.height(3.dp))
                                    Text(
                                        text = statusSub,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colorResource(R.color.muted),
                                    )
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(colorResource(R.color.background).copy(alpha = 0.65f))
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Wifi,
                                    contentDescription = null,
                                    tint = if (wifiEp != null) colorResource(R.color.accent) else colorResource(R.color.muted),
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = if (wifiEp != null) getString(R.string.ui_hotspot_ready, wifiEp) else getString(R.string.ui_hotspot_waiting),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (wifiEp != null) colorResource(R.color.text) else colorResource(R.color.muted),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                // Two Metric Tiles: Paired Devices + Call Audio
                val count = app.keys.centrals().size
                val (audioLabel, audioTone) = when {
                    app.hub.helper.audioLevel() == "unavailable" -> getString(R.string.ui_audio_none) to UiTone.WARN
                    helperUp -> getString(R.string.ui_audio_working) to UiTone.OK
                    else -> getString(R.string.ui_audio_stopped) to UiTone.WARN
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MetricTile(
                        value = java.text.NumberFormat.getIntegerInstance().format(count),
                        label = getString(R.string.ui_paired_devices),
                        tone = null,
                        modifier = Modifier.weight(1f),
                    ) { startActivity(Intent(this@MainActivity, PairActivity::class.java)) }
                    MetricTile(
                        value = audioLabel,
                        label = getString(R.string.ui_call_audio),
                        tone = audioTone,
                        modifier = Modifier.weight(1f),
                    ) { startActivity(Intent(this@MainActivity, HelpActivity::class.java)) }
                }

                // Dialer & Finish Setup
                SimCard(padding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
                    SimRow(
                        icon = Icons.Rounded.Dialpad,
                        tone = UiTone.ACCENT,
                        title = getString(R.string.main_phone),
                        subtitle = getString(R.string.ui_main_phone_sub),
                        trailing = { SimChevron() },
                    ) { startActivity(Intent(this@MainActivity, DialerActivity::class.java)) }
                    if (left > 0) {
                        SimRow(
                            icon = Icons.Rounded.Schedule,
                            tone = UiTone.ACCENT,
                            title = getString(R.string.ui_finish_setup),
                            subtitle = pluralStringResource(R.plurals.ui_steps_left, left, left),
                            showDividerAbove = true,
                            trailing = { SimChevron() },
                        ) { later = false }
                    }
                }

                // SIMs & Battery Telemetry Card
                ThisPhoneCard()

                // Settings & Version Card
                SimCard(padding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
                    val micDesc = getString(
                        when (app.hub.audio.mic) {
                            MicPath.Setting.MUTE -> R.string.ui_mic_muted
                            MicPath.Setting.OPEN -> R.string.ui_mic_open
                            else -> R.string.ui_mic_out
                        },
                    )
                    SimRow(
                        icon = Icons.Rounded.Mic,
                        tone = UiTone.NEUTRAL,
                        title = getString(R.string.ui_mic_title),
                        subtitle = micDesc,
                        trailing = { SimChevron() },
                    ) { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
                    SimRow(
                        icon = Icons.Rounded.Download,
                        tone = UiTone.NEUTRAL,
                        title = getString(R.string.ui_version, SharedActions.versionName(this@MainActivity)),
                        subtitle = UpdateUi.status(this@MainActivity, updater) ?: getString(R.string.ui_updates_tap),
                        showDividerAbove = true,
                        trailing = { SimChevron() },
                    ) { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
                }

                Text(
                    text = getString(R.string.ui_keep_charging),
                    style = MaterialTheme.typography.bodySmall,
                    color = colorResource(R.color.muted),
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                )

                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TextButton(onClick = { SharedActions.openWeb(this@MainActivity, SharedActions.REPO) }) {
                        Icon(Icons.Rounded.Code, contentDescription = null, tint = colorResource(R.color.muted), modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = getString(R.string.ui_footer_github, SharedActions.versionName(this@MainActivity)),
                            style = MaterialTheme.typography.bodySmall,
                            color = colorResource(R.color.muted),
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                SimPrimaryButton(
                    text = getString(if (app.keys.isPaired) R.string.ui_pair_another else R.string.ui_pair_iphone),
                ) { startActivity(Intent(this@MainActivity, PairActivity::class.java)) }
            }
        }
    }

    @Composable
    private fun WarningCard(
        icon: ImageVector,
        title: String,
        body: String?,
        action: String?,
        onAction: (() -> Unit)?,
    ) {
        SimCard(tone = UiTone.WARN) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(icon, contentDescription = null, tint = colorResource(R.color.warn), modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = colorResource(R.color.text))
                    if (!body.isNullOrEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(body, style = MaterialTheme.typography.bodySmall, color = colorResource(R.color.muted))
                    }
                    if (action != null && onAction != null) {
                        Spacer(Modifier.height(10.dp))
                        SimChip(text = action, tone = UiTone.ACCENT, onClick = onAction)
                    }
                }
            }
        }
    }

    @Composable
    private fun MetricTile(
        value: String,
        label: String,
        tone: UiTone?,
        modifier: Modifier = Modifier,
        onClick: () -> Unit,
    ) {
        Surface(
            modifier = modifier
                .clip(RoundedCornerShape(20.dp))
                .clickable(onClick = onClick),
            shape = RoundedCornerShape(20.dp),
            color = colorResource(R.color.surface),
            border = androidx.compose.foundation.BorderStroke(1.dp, colorResource(R.color.surface_border)),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.headlineMedium,
                    color = if (tone != null) toneColor(tone) else colorResource(R.color.text),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(text = label, style = MaterialTheme.typography.bodySmall, color = colorResource(R.color.muted))
            }
        }
    }

    @Composable
    private fun ThisPhoneCard() {
        val sims = app.sims.sims()
        val bat = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bat?.let { it.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / maxOf(1, it.getIntExtra(BatteryManager.EXTRA_SCALE, 100)) } ?: 0
        val plugged = (bat?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

        data class CellData(val label: String, val value: String, val detail: String, val tone: UiTone, val signal: Int?)

        val cells = ArrayList<CellData>()
        for (sim in sims) {
            val service = sim.optString("service", "in") == "in"
            val label = getString(R.string.ui_sim_n, sim.optInt("slot") + 1)
            val sub = if (service) sim.optString("net") else getString(R.string.ui_no_service)
            cells += CellData(
                label = label,
                value = sim.optString("carrier").ifEmpty { sim.optString("name") },
                detail = sub,
                tone = if (service) UiTone.OK else UiTone.WARN,
                signal = if (service) sim.optInt("signal") else null,
            )
        }
        cells += CellData(
            label = getString(R.string.ui_battery),
            value = java.text.NumberFormat.getPercentInstance().format(level / 100.0),
            detail = getString(if (plugged) R.string.ui_charging else R.string.ui_not_charging),
            tone = if (plugged || level > 30) UiTone.OK else UiTone.WARN,
            signal = null,
        )

        SimCard {
            SimSectionHeader(getString(R.string.ui_this_phone))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                cells.chunked(2).forEach { pair ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { cell ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(colorResource(R.color.background))
                                    .border(1.dp, colorResource(R.color.surface_border), RoundedCornerShape(16.dp))
                                    .padding(12.dp),
                            ) {
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(toneColor(cell.tone)),
                                        )
                                        Spacer(Modifier.width(7.dp))
                                        Text(
                                            text = cell.label,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colorResource(R.color.muted),
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (cell.signal != null) {
                                            SignalBars(cell.signal)
                                        } else {
                                            Icon(
                                                imageVector = if (plugged) Icons.Rounded.BatteryChargingFull else Icons.Rounded.BatteryStd,
                                                contentDescription = null,
                                                tint = toneColor(cell.tone),
                                                modifier = Modifier.size(15.dp),
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(5.dp))
                                    Text(
                                        text = cell.value,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = colorResource(R.color.text),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (cell.detail.isNotEmpty()) {
                                        Text(
                                            text = cell.detail,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colorResource(R.color.muted),
                                        )
                                    }
                                }
                            }
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun SignalBars(level: Int) {
        androidx.compose.runtime.CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(
                modifier = Modifier.semantics { contentDescription = "$level/4" },
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                for (i in 1..4) {
                    val active = i <= level
                    Box(
                        modifier = Modifier
                            .width(3.dp)
                            .height((3 + i * 3).dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(
                                if (active) colorResource(R.color.ok) else colorResource(R.color.muted).copy(alpha = 0.3f),
                            ),
                    )
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun requestDialerRole() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= 29) {
                val roles = getSystemService(RoleManager::class.java)
                if (roles == null || !roles.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                    dialerRequestMessage = R.string.dialer_role_unavailable
                    Log.w("Tether", "Default dialer role unavailable on SDK ${Build.VERSION.SDK_INT}")
                    tick++
                    return
                }
                roles.createRequestRoleIntent(RoleManager.ROLE_DIALER)
            } else {
                Intent(android.telecom.TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                    .putExtra(android.telecom.TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName)
            }
            dialerRequestMessage = null
            startActivityForResult(intent, REQUEST_DIALER_ROLE)
        } catch (e: ActivityNotFoundException) {
            dialerRequestUnavailable(e)
        } catch (e: SecurityException) {
            dialerRequestUnavailable(e)
        }
    }

    private fun dialerRequestUnavailable(e: RuntimeException) {
        Log.w("Tether", "Could not open default dialer request", e)
        dialerRequestMessage = R.string.dialer_role_request_failed
        tick++
    }

    @Deprecated("The platform role request uses the Activity result API.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_DIALER_ROLE) return
        val held = app.sims.isDialer()
        Log.i("Tether", "Default dialer request: result=$resultCode held=$held sdk=${Build.VERSION.SDK_INT}")
        dialerRequestMessage = dialerRoleMessage(held, resultCode)
        tick++
        if (held) app.hub.refresh()
    }

    private companion object {
        const val REQUEST_DIALER_ROLE = 2
        const val PREF_SETUP_LATER = "ui_setup_later"
    }
}

internal fun dialerRoleMessage(held: Boolean, resultCode: Int): Int? = when {
    held -> null
    resultCode == Activity.RESULT_OK -> R.string.dialer_role_unconfirmed
    else -> R.string.dialer_role_not_granted
}
