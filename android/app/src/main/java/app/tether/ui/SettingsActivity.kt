package app.tether.ui

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.tether.R
import app.tether.TetherApp
import app.tether.audio.CallForwardMemory
import app.tether.audio.UplinkPreference.Method
import app.tether.data.SmsAlerts
import app.tether.helper.CallAudio
import app.tether.helper.LocalMutes
import app.tether.helper.MicPath
import app.tether.link.Hub
import app.tether.telecom.CallRegistry
import app.tether.ui.compose.SimCard
import app.tether.ui.compose.SimChip
import app.tether.ui.compose.SimLinkTheme
import app.tether.ui.compose.SimRow
import app.tether.ui.compose.SimSectionHeader
import app.tether.ui.compose.SimTopBar
import app.tether.ui.compose.UiTone
import app.tether.update.UpdateUi

/** Settings screen in Jetpack Compose + Material 3. */
class SettingsActivity : ComponentActivity() {
    private lateinit var app: TetherApp
    private val updater by lazy { SharedActions.updater(this) }
    private var tick by mutableIntStateOf(0)
    private var moduleAsked by mutableStateOf(false)
    private var moduleBusy by mutableStateOf(false)

    private val refreshListener: () -> Unit = { runOnUiThread { tick++ } }

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(Language.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as TetherApp
        setContent {
            SimLinkTheme {
                val _t = tick
                SettingsScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.hub.addListener(refreshListener)
        updater.addListener(refreshListener)
        tick++
    }

    override fun onPause() {
        app.hub.removeListener(refreshListener)
        updater.removeListener(refreshListener)
        super.onPause()
    }

    @Composable
    private fun SettingsScreen() {
        if (tick < 0) return
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
            color = colorResource(R.color.background),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                SimTopBar(title = getString(R.string.ui_settings), onBack = { finish() })

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (app.hub.helper.audioLevel() != "unavailable") {
                        MicrophoneCard()
                        UplinkMethodCard()
                    }
                    CallAudioFixCard()

                    // Call screen on this phone
                    SimCard(padding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
                        val callScreenTitle = getString(R.string.ui_call_screen)
                        val callScreenOn = app.prefs.getBoolean(Hub.PREF_CALL_SCREEN, true)
                        SimRow(
                            icon = Icons.Rounded.Call,
                            tone = UiTone.NEUTRAL,
                            title = callScreenTitle,
                            subtitle = getString(R.string.ui_call_screen_sub),
                            trailing = {
                                SimSwitch(checked = callScreenOn, description = callScreenTitle) { on ->
                                    app.prefs.edit().putBoolean(Hub.PREF_CALL_SCREEN, on).apply()
                                    tick++
                                }
                            },
                        )
                    }

                    if (Build.VERSION.SDK_INT >= 30) {
                        SimCard(padding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
                            SimRow(
                                title = getString(R.string.sms_alert_access),
                                subtitle = getString(R.string.sms_alert_explain),
                                onClick = {
                                    val component = ComponentName(this@SettingsActivity, SmsAlerts::class.java)
                                    runCatching {
                                        startActivity(
                                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                                                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString()),
                                        )
                                    }.onFailure {
                                        runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                                    }
                                },
                            )
                        }
                    }

                    // Updates card
                    SimCard {
                        SimSectionHeader(getString(R.string.ui_updates))
                        SimRow(
                            icon = Icons.Rounded.Download,
                            tone = UiTone.NEUTRAL,
                            title = getString(R.string.ui_version, SharedActions.versionName(this@SettingsActivity)),
                            subtitle = UpdateUi.status(this@SettingsActivity, updater),
                        )
                        UpdateUi.button(this@SettingsActivity, updater)?.let { label ->
                            Spacer(Modifier.height(6.dp))
                            SimChip(text = label, tone = UiTone.ACCENT) {
                                UpdateUi.onTap(this@SettingsActivity, updater, CallRegistry.active().isNotEmpty())
                                tick++
                            }
                            Spacer(Modifier.height(4.dp))
                        }
                        val dailyLabel = getString(R.string.ui_daily_check)
                        SimRow(
                            title = dailyLabel,
                            showDividerAbove = true,
                            trailing = {
                                SimSwitch(checked = updater.daily, description = dailyLabel) { on ->
                                    updater.daily = on
                                    tick++
                                }
                            },
                        )
                    }

                    // Language card
                    SimCard {
                        SimSectionHeader(getString(R.string.ui_language))
                        val current = Language.get(this@SettingsActivity)
                        val tags = listOf("") + Language.TAGS
                        tags.forEachIndexed { i, tag ->
                            SimRow(
                                title = if (tag.isEmpty()) getString(R.string.ui_same_as_phone) else Language.nativeName(tag),
                                showDividerAbove = i > 0,
                                leading = {
                                    RadioButton(
                                        selected = tag == current,
                                        onClick = null,
                                        modifier = Modifier.semantics { selected = tag == current },
                                        colors = RadioButtonDefaults.colors(
                                            selectedColor = colorResource(R.color.accent),
                                            unselectedColor = colorResource(R.color.muted),
                                        ),
                                    )
                                },
                                onClick = {
                                    Language.set(this@SettingsActivity, tag)
                                    if (Build.VERSION.SDK_INT < 33) recreate() else tick++
                                },
                            )
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        TextButton(onClick = { SharedActions.openWeb(this@SettingsActivity, SharedActions.REPO) }) {
                            androidx.compose.material3.Icon(Icons.Rounded.Code, contentDescription = null, tint = colorResource(R.color.muted))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = getString(R.string.ui_footer_github, SharedActions.versionName(this@SettingsActivity)),
                                style = MaterialTheme.typography.bodySmall,
                                color = colorResource(R.color.muted),
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }

    @Composable
    private fun MicrophoneCard() {
        if (tick < 0) return
        val mic = app.hub.audio.mic
        val choices = listOf(
            Triple(MicPath.Setting.AUTO, R.string.ui_mic_out_choice, R.string.ui_mic_out_sub),
            Triple(MicPath.Setting.MUTE, R.string.ui_mic_muted, R.string.ui_mic_muted_sub),
            Triple(MicPath.Setting.OPEN, R.string.ui_mic_open, R.string.ui_mic_open_sub),
        )
        SimCard {
            SimSectionHeader(getString(R.string.ui_mic_title))
            choices.forEachIndexed { idx, (choice, title, sub) ->
                SimRow(
                    title = getString(title),
                    subtitle = getString(sub),
                    showDividerAbove = idx > 0,
                    leading = {
                        RadioButton(
                            selected = choice == mic,
                            onClick = null,
                            modifier = Modifier.semantics { selected = choice == mic },
                            colors = RadioButtonDefaults.colors(
                                selectedColor = colorResource(R.color.accent),
                                unselectedColor = colorResource(R.color.muted),
                            ),
                        )
                    },
                    onClick = {
                        Thread { app.hub.audio.setMic(choice); app.hub.pushStatus() }.start()
                    },
                )
            }

            val h = app.hub.audio.helperStatus()
            val autoFailed = mic == MicPath.Setting.AUTO && (
                Build.VERSION.SDK_INT < 33 ||
                    CallAudio.hasSamsungCallMute ||
                    CallAudio.silence == CallAudio.Silence.MEDIATEK ||
                    app.hub.audio.redirectMemory().let { m ->
                        m[MicPath.Redirect.CALL_REDIRECT]?.usable == false &&
                            (m[MicPath.Redirect.CALL_SCREENING]?.usable ?: false) == false
                    }
                )
            val blocked = mic == MicPath.Setting.MUTE && app.hub.audio.memory() == LocalMutes.Memory.BREAKS_UPLINK
            val unsupported = mic == MicPath.Setting.MUTE && !LocalMutes.canMute(CallAudio.silence, codecMic = app.hub.helper.codecMic)
            val inCallMusic = unsupported && LocalMutes.canMute(CallAudio.silence, "telephony_tx")
            val vendor = autoFailed && LocalMutes.autoPlan(CallAudio.silence, app.hub.audio.memory(), codecMic = app.hub.helper.codecMic).vendorMic
            val autoAndroid = mic == MicPath.Setting.AUTO && LocalMutes.autoTelecom(CallAudio.silence, "telephony_tx") &&
                app.hub.audio.memory().let { it != LocalMutes.Memory.BREAKS_UPLINK && it != LocalMutes.Memory.UNVERIFIED }
            val callFwd = app.hub.audio.callFwdAllowed && app.hub.audio.callFwdMemory() == CallForwardMemory.Value.OK
            val note = getString(
                when {
                    callFwd -> R.string.mic_callfwd_note
                    vendor && !CallAudio.silence.vendorMicKeys -> R.string.mic_auto_codec
                    vendor -> R.string.mic_auto_vendor
                    autoAndroid -> R.string.mic_auto_android
                    autoFailed -> R.string.mic_auto_unavailable
                    mic == MicPath.Setting.AUTO -> R.string.mic_auto_note
                    inCallMusic -> R.string.mic_mute_incall_music
                    unsupported -> R.string.mic_mute_unsupported
                    blocked -> R.string.mic_mute_blocked
                    mic == MicPath.Setting.MUTE -> R.string.mic_mute_on
                    else -> R.string.mic_open_note
                },
            )
            val warn = blocked || (unsupported && !inCallMusic) || (autoFailed && !vendor)
            Spacer(Modifier.height(6.dp))
            Text(
                text = note,
                style = MaterialTheme.typography.bodySmall,
                color = colorResource(if (warn) R.color.warn else R.color.muted),
            )
            h.optString("micPath").takeIf { it.isNotEmpty() }?.let { p ->
                Spacer(Modifier.height(4.dp))
                Text(
                    text = when (p) {
                        "off" -> getString(R.string.mic_now_off, app.hub.helper.lastMic?.optString("mode") ?: "")
                        "muted" -> getString(R.string.mic_now_muted)
                        else -> getString(R.string.mic_now_open)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colorResource(R.color.muted),
                )
            }
            h.optString("uplink").takeIf { it.isNotEmpty() }?.let { u ->
                Spacer(Modifier.height(4.dp))
                Text(
                    text = getString(R.string.uplink_title) + ": " + getString(
                        when (u) {
                            "ok" -> R.string.uplink_ok
                            "checking" -> R.string.uplink_checking
                            "muted-locally-fixed" -> if (mic == MicPath.Setting.MUTE) R.string.uplink_fixed else R.string.uplink_fixed_redirect
                            "off" -> R.string.uplink_off
                            else -> R.string.uplink_unverified
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colorResource(if (u == "muted-locally-fixed") R.color.warn else R.color.muted),
                )
            }
            if (Build.MANUFACTURER.equals("samsung", ignoreCase = true)) {
                val cfLabel = getString(R.string.ui_callfwd_switch)
                SimRow(
                    title = cfLabel,
                    subtitle = getString(R.string.ui_callfwd_switch_sub),
                    showDividerAbove = true,
                    trailing = {
                        SimSwitch(checked = app.hub.audio.callFwdAllowed, description = cfLabel) { on ->
                            app.hub.audio.setCallFwdAllowed(on)
                            tick++
                        }
                    },
                )
            }
        }
    }

    @Composable
    private fun UplinkMethodCard() {
        if (tick < 0) return
        val preference = app.hub.uplinkPreference
        val selection = preference.selection
        val preferred = preference.preferred
        SimCard {
            SimSectionHeader(getString(R.string.ui_uplink_method))
            Method.entries.forEachIndexed { idx, method ->
                val label = when {
                    method != Method.AUTO -> method.wire
                    selection == Method.AUTO && preferred != Method.AUTO -> getString(R.string.ui_uplink_auto_preferred, preferred.wire)
                    else -> getString(R.string.ui_uplink_auto)
                }
                SimRow(
                    title = label,
                    showDividerAbove = idx > 0,
                    leading = {
                        RadioButton(
                            selected = method == selection,
                            onClick = null,
                            modifier = Modifier.semantics { selected = method == selection },
                            colors = RadioButtonDefaults.colors(
                                selectedColor = colorResource(R.color.accent),
                                unselectedColor = colorResource(R.color.muted),
                            ),
                        )
                    },
                    onClick = {
                        preference.select(method)
                        tick++
                    },
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = getString(R.string.ui_uplink_method_help),
                style = MaterialTheme.typography.bodySmall,
                color = colorResource(R.color.muted),
            )
        }
    }

    @Composable
    private fun CallAudioFixCard() {
        val h = app.hub.helper
        if (!moduleAsked && h.connected) {
            moduleAsked = true
            Thread { h.module("state"); runOnUiThread { if (!isFinishing) tick++ } }.start()
        }
        val m = h.module ?: return
        val state = m.optString("state")
        if (state !in FIX_SHOWN) return
        val why = m.optString("why")
        val (note, warn) = when (state) {
            "available" -> getString(R.string.fix_available) to true
            "pending" -> getString(R.string.fix_pending) to false
            "active" -> getString(R.string.fix_active) to false
            "inactive" -> getString(R.string.fix_inactive, why) to true
            "removing" -> getString(R.string.fix_removing) to false
            "not-for" -> getString(R.string.fix_not_for, why) to true
            "no-magisk" -> getString(R.string.fix_no_magisk) to true
            else -> getString(R.string.fix_no_root) to true
        }
        SimCard {
            SimSectionHeader(getString(R.string.fix_title))
            Text(
                text = if (moduleBusy) getString(R.string.fix_installing) else note,
                style = MaterialTheme.typography.bodySmall,
                color = colorResource(if (warn && !moduleBusy) R.color.warn else R.color.muted),
            )
            m.optString("error").takeIf { it.isNotEmpty() }?.let {
                Spacer(Modifier.height(4.dp))
                Text(getString(R.string.fix_failed, it), style = MaterialTheme.typography.bodySmall, color = colorResource(R.color.bad))
            }
            if (!moduleBusy) {
                Row(modifier = Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (state) {
                        "available" -> SimChip(getString(R.string.fix_install)) { ask(R.string.fix_confirm, R.string.fix_install) { act("install") } }
                        "pending", "removing" -> SimChip(getString(R.string.fix_reboot)) { ask(R.string.fix_reboot_confirm, R.string.fix_reboot) { act("reboot") } }
                    }
                    if (state == "pending" || state == "active" || state == "inactive") {
                        SimChip(getString(R.string.fix_remove)) { ask(R.string.fix_remove_confirm, R.string.fix_remove) { act("remove") } }
                    }
                }
            }
        }
    }

    @Composable
    private fun SimSwitch(checked: Boolean, description: String, onCheckedChange: (Boolean) -> Unit) {
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = description },
            colors = SwitchDefaults.colors(
                checkedThumbColor = colorResource(R.color.background),
                checkedTrackColor = colorResource(R.color.accent),
                uncheckedThumbColor = colorResource(R.color.muted),
                uncheckedTrackColor = colorResource(R.color.surface_elevated),
            ),
        )
    }

    private fun ask(message: Int, ok: Int, then: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(ok) { _, _ -> then() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun act(action: String) {
        moduleBusy = true
        Thread {
            app.hub.helper.module(action)
            moduleBusy = false
            runOnUiThread { if (!isFinishing) tick++ }
        }.start()
    }

    private companion object {
        val FIX_SHOWN = setOf("available", "pending", "active", "inactive", "removing", "not-for", "no-root", "no-magisk")
    }
}
