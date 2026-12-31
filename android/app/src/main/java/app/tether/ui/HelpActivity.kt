package app.tether.ui

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.widget.Toast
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ListAlt
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.tether.R
import app.tether.TetherApp
import app.tether.report.PhoneReport
import app.tether.report.ReportUi
import app.tether.ui.compose.SimCard
import app.tether.ui.compose.SimChevron
import app.tether.ui.compose.SimChip
import app.tether.ui.compose.SimLinkTheme
import app.tether.ui.compose.SimPrimaryButton
import app.tether.ui.compose.SimRow
import app.tether.ui.compose.SimSectionHeader
import app.tether.ui.compose.SimTopBar
import app.tether.ui.compose.UiTone

/** Help & diagnostics screen in Jetpack Compose: audio helper, TCP ADB, self-test, link log, and problem report. */
class HelpActivity : ComponentActivity() {
    private lateinit var app: TetherApp
    private var tick by mutableIntStateOf(0)
    private val refreshListener: () -> Unit = { runOnUiThread { tick++ } }

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(Language.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as TetherApp
        setContent {
            SimLinkTheme {
                val _t = tick
                HelpScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.hub.addListener(refreshListener)
        tick++
    }

    override fun onPause() {
        app.hub.removeListener(refreshListener)
        super.onPause()
    }

    @Composable
    private fun HelpScreen() {
        if (tick < 0) return
        val h = app.hub.audio.helperStatus()
        val running = SharedActions.helperRunning(app)
        val tcp = SharedActions.tcpDebuggingOn(app)

        Surface(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
            color = colorResource(R.color.background),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                SimTopBar(title = getString(R.string.ui_help), onBack = { finish() })

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    for (p in SharedActions.audioProblems(this@HelpActivity, app) { tick++ }) {
                        SimCard(tone = UiTone.WARN) {
                            Row(verticalAlignment = Alignment.Top) {
                                val ic = when (p.key) {
                                    "needsWifi" -> Icons.Rounded.Wifi
                                    "unavailable", "blocked", "wifi" -> Icons.Rounded.MicOff
                                    else -> Icons.Rounded.WarningAmber
                                }
                                Icon(ic, contentDescription = null, tint = colorResource(R.color.warn), modifier = Modifier.size(22.dp))
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(p.title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = colorResource(R.color.text))
                                    Spacer(Modifier.height(4.dp))
                                    Text(p.body, style = MaterialTheme.typography.bodySmall, color = colorResource(R.color.muted))
                                    if (p.action != null && p.onAction != null) {
                                        Spacer(Modifier.height(10.dp))
                                        SimChip(p.action, onClick = p.onAction)
                                    }
                                }
                            }
                        }
                    }

                    // Audio Helper & ADB Card
                    SimCard {
                        SimSectionHeader(getString(R.string.ui_call_audio))
                        if (app.hub.helper.audioLevel() == "fallback") {
                            Text(
                                text = getString(R.string.audio_android11_12),
                                style = MaterialTheme.typography.bodySmall,
                                color = colorResource(R.color.muted),
                                modifier = Modifier.padding(bottom = 6.dp),
                            )
                        }
                        val sub = if (running) {
                            getString(R.string.helper_running, h.optString("method", "auto")) +
                                (h.optString("capture").takeIf { it.isNotEmpty() }?.let { " · " + getString(R.string.helper_capture, it) } ?: "")
                        } else {
                            app.hub.helper.failure?.let { getString(R.string.helper_failed, it) } ?: getString(R.string.helper_stopped)
                        }
                        SimRow(
                            icon = Icons.Rounded.GraphicEq,
                            tone = if (running) UiTone.OK else UiTone.WARN,
                            title = getString(R.string.step_helper),
                            subtitle = sub,
                            trailing = if (running) null else {
                                {
                                    TextButton(
                                        onClick = {
                                            Toast.makeText(this@HelpActivity, R.string.helper_starting, Toast.LENGTH_SHORT).show()
                                            Thread {
                                                val err = app.hub.helper.ensureRunning()
                                                app.hub.refresh()
                                                runOnUiThread {
                                                    Toast.makeText(
                                                        this@HelpActivity,
                                                        if (err == null) getString(R.string.helper_started) else getString(R.string.helper_failed, err),
                                                        Toast.LENGTH_LONG,
                                                    ).show()
                                                    tick++
                                                }
                                            }.start()
                                        },
                                    ) { Text(getString(R.string.action_start), color = colorResource(R.color.accent)) }
                                }
                            },
                        )

                        if (!running && h.optString("why") != "wifi" && app.hub.helper.failure != null && Build.VERSION.SDK_INT >= 30) {
                            Spacer(Modifier.height(4.dp))
                            Text(getString(R.string.helper_failed_help), style = MaterialTheme.typography.bodySmall, color = colorResource(R.color.muted))
                            Spacer(Modifier.height(8.dp))
                            SimChip(getString(R.string.pair_adb_again), Icons.Rounded.Wifi) {
                                SharedActions.startWirelessDebuggingPairing(this@HelpActivity)
                            }
                            Spacer(Modifier.height(4.dp))
                        }

                        if (Build.VERSION.SDK_INT >= 30) {
                            val done = SharedActions.wirelessDebuggingDone(app)
                            SimRow(
                                icon = Icons.Rounded.Wifi,
                                tone = if (done) UiTone.OK else UiTone.NEUTRAL,
                                title = getString(R.string.step_adb),
                                subtitle = getString(if (done) R.string.ui_paired else R.string.ui_not_set_up),
                                showDividerAbove = true,
                                trailing = {
                                    TextButton(onClick = { SharedActions.startWirelessDebuggingPairing(this@HelpActivity) }) {
                                        Text(getString(if (done) R.string.ui_pair_again else R.string.action_pair), color = colorResource(R.color.accent))
                                    }
                                },
                            )
                        }

                        val tcpTitle = getString(R.string.ui_tcp)
                        SimRow(
                            icon = Icons.Rounded.Lan,
                            tone = if (tcp) UiTone.OK else UiTone.NEUTRAL,
                            title = tcpTitle,
                            subtitle = if (tcp) getString(R.string.adb_tcp_on, SharedActions.tcpPort(app)) else getString(R.string.ui_tcp_sub),
                            showDividerAbove = true,
                            trailing = {
                                Switch(
                                    checked = tcp,
                                    onCheckedChange = { on ->
                                        if (on) SharedActions.enableTcpAdb(this@HelpActivity, app) { tick++ }
                                        else SharedActions.turnOffTcpAdb(this@HelpActivity, app) { tick++ }
                                    },
                                    modifier = Modifier.semantics { contentDescription = tcpTitle },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = colorResource(R.color.background),
                                        checkedTrackColor = colorResource(R.color.accent),
                                        uncheckedThumbColor = colorResource(R.color.muted),
                                        uncheckedTrackColor = colorResource(R.color.surface_elevated),
                                    ),
                                )
                            },
                        )
                    }

                    // Call Audio Self-Test Card
                    SimCard {
                        SimSectionHeader(getString(R.string.ui_selftest))
                        val st = app.hub.lastSelftest
                        if (st != null) {
                            val methods = st.optJSONArray("methods")
                            val lines = (0 until (methods?.length() ?: 0)).joinToString("\n") {
                                val m = methods!!.getJSONObject(it)
                                "${if (m.optBoolean("ok")) "✓" else "✗"} ${m.optString("name")}  ${m.optString("note")}"
                            }
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Text(
                                    text = getString(R.string.selftest_result, st.optString("chosen", "–")) + "\n" + lines,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = colorResource(R.color.muted),
                                    modifier = Modifier.padding(vertical = 4.dp),
                                )
                            }
                        } else {
                            Text(
                                text = getString(R.string.ui_selftest_none),
                                style = MaterialTheme.typography.bodySmall,
                                color = colorResource(R.color.muted),
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        SimChip(getString(R.string.ui_run_selftest), Icons.Rounded.GraphicEq) {
                            Thread { app.hub.selftest() }.start()
                        }
                    }

                    // Link Log Card
                    SimCard(padding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
                        SimRow(
                            icon = Icons.AutoMirrored.Rounded.ListAlt,
                            tone = UiTone.NEUTRAL,
                            title = getString(R.string.link_log),
                            subtitle = getString(R.string.ui_link_log_sub),
                            trailing = { SimChevron() },
                        ) { SharedActions.showLinkLog(this@HelpActivity) }
                    }

                    // Project Links Card
                    SimCard(padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                        SimSectionHeader(getString(R.string.ui_project))
                        SimRow(
                            icon = Icons.Rounded.Code,
                            tone = UiTone.ACCENT,
                            title = getString(R.string.ui_github),
                            subtitle = getString(R.string.ui_github_sub),
                            trailing = { Icon(Icons.Rounded.OpenInNew, contentDescription = null, tint = colorResource(R.color.muted), modifier = Modifier.size(18.dp)) },
                        ) { SharedActions.openWeb(this@HelpActivity, SharedActions.REPO) }
                        SimRow(
                            icon = Icons.Rounded.BugReport,
                            tone = UiTone.NEUTRAL,
                            title = getString(R.string.ui_report_issue),
                            subtitle = getString(R.string.ui_report_issue_sub),
                            showDividerAbove = true,
                            trailing = { Icon(Icons.Rounded.OpenInNew, contentDescription = null, tint = colorResource(R.color.muted), modifier = Modifier.size(18.dp)) },
                        ) { SharedActions.openWeb(this@HelpActivity, SharedActions.NEW_ISSUE) }
                    }

                    Text(
                        text = getString(R.string.ui_licence, SharedActions.versionName(this@HelpActivity)),
                        style = MaterialTheme.typography.bodySmall,
                        color = colorResource(R.color.muted),
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = getString(R.string.ui_report_sub),
                        style = MaterialTheme.typography.bodySmall,
                        color = colorResource(R.color.muted),
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(6.dp))
                    SimPrimaryButton(text = getString(R.string.report_title)) {
                        ReportUi.send(this@HelpActivity) { PhoneReport.build(app) }
                    }
                }
            }
        }
    }
}
