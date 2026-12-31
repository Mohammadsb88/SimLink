package app.tether.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tether.R
import app.tether.TetherApp
import app.tether.core.PairingCode
import app.tether.link.Keys
import app.tether.link.LinkService
import app.tether.ui.compose.SimCard
import app.tether.ui.compose.SimChip
import app.tether.ui.compose.SimIconBadge
import app.tether.ui.compose.SimLinkTheme
import app.tether.ui.compose.SimPrimaryButton
import app.tether.ui.compose.SimRow
import app.tether.ui.compose.SimSectionHeader
import app.tether.ui.compose.SimTopBar
import app.tether.ui.compose.UiTone
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/**
 * Pairing screen in Jetpack Compose: crisp white-framed QR code with countdown,
 * hotspot direct-link badge, legacy code toggle, paired devices list, and success view.
 */
class PairActivity : ComponentActivity() {
    private lateinit var app: TetherApp
    private val main = Handler(Looper.getMainLooper())
    private var qrUntil by mutableLongStateOf(0L)
    private var qrBitmap by mutableStateOf<Bitmap?>(null)
    private var qrLegacy by mutableStateOf(false)
    private var pairedAtOpen = -1
    private var newDevice by mutableStateOf<String?>(null)
    private var nowSec by mutableLongStateOf(System.currentTimeMillis() / 1000)
    private var tick by mutableIntStateOf(0)
    private val refreshListener: () -> Unit = { runOnUiThread { tick++ } }

    private val ticker = object : Runnable {
        override fun run() {
            nowSec = System.currentTimeMillis() / 1000
            if (qrUntil > 0) main.postDelayed(this, 1000)
        }
    }

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(Language.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as TetherApp
        pairedAtOpen = app.keys.centrals().size
        showCode()
        setContent {
            SimLinkTheme {
                val _t = tick
                PairScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.hub.addListener(refreshListener)
        main.postDelayed(ticker, 1000)
        tick++
    }

    override fun onPause() {
        app.hub.removeListener(refreshListener)
        main.removeCallbacks(ticker)
        super.onPause()
    }

    private fun showCode() {
        qrLegacy = false
        drawQr(app.keys.openPairing())
        qrUntil = app.keys.pairingExpiry
        nowSec = System.currentTimeMillis() / 1000
    }

    private fun drawQr(code: PairingCode) {
        val size = 720
        val m = QRCodeWriter().encode(
            if (qrLegacy) code.encode() else code.link(),
            BarcodeFormat.QR_CODE,
            size,
            size,
            mapOf(EncodeHintType.MARGIN to 1),
        )
        val px = IntArray(size * size) { if (m[it % size, it / size]) Color.BLACK else Color.WHITE } // theme: ok QR must be black on white
        qrBitmap = Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }

    @Composable
    private fun PairScreen() {
        if (tick < 0) return
        val centrals = app.keys.centrals()
        if (newDevice == null && pairedAtOpen >= 0 && centrals.size > pairedAtOpen) {
            newDevice = centrals.last().name
        }

        Surface(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
            color = colorResource(R.color.background),
        ) {
            val pairedName = newDevice
            if (pairedName != null) {
                SuccessView(pairedName)
            } else {
                PairingView(centrals)
            }
        }
    }

    @Composable
    private fun PairingView(centrals: List<Keys.Central>) {
        val remaining = (qrUntil / 1000 - nowSec).coerceAtLeast(0)
        val activeQr = qrUntil > 0 && remaining > 0 && app.keys.currentToken() != null
        val wifiEp = LinkService.running?.wifiPeripheral?.primaryEndpoint()

        Column(modifier = Modifier.fillMaxSize()) {
            SimTopBar(title = getString(R.string.ui_pair_title), onBack = { finish() })

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SimCard {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (activeQr && qrBitmap != null) {
                            val scanDesc = getString(R.string.ui_pair_scan)
                            // theme: ok white frame for camera contrast
                            Box(
                                modifier = Modifier
                                    .padding(top = 6.dp, bottom = 16.dp)
                                    .clip(RoundedCornerShape(22.dp))
                                    .background(colorResource(R.color.text))
                                    .padding(14.dp),
                            ) {
                                Image(
                                    bitmap = qrBitmap!!.asImageBitmap(),
                                    contentDescription = scanDesc,
                                    modifier = Modifier
                                        .size(220.dp)
                                        .semantics { contentDescription = scanDesc },
                                )
                            }
                            Text(
                                text = getString(R.string.ui_pair_scan),
                                style = MaterialTheme.typography.titleMedium,
                                color = colorResource(R.color.text),
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = getString(if (qrLegacy) R.string.pair_hint_old else R.string.ui_pair_scan_sub),
                                style = MaterialTheme.typography.bodySmall,
                                color = colorResource(R.color.muted),
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(12.dp))
                            SimChip(
                                text = getString(R.string.ui_expires_in, remaining / 60, remaining % 60),
                                icon = Icons.Rounded.Schedule,
                                tone = UiTone.ACCENT,
                            )
                            if (wifiEp != null) {
                                Spacer(Modifier.height(8.dp))
                                SimChip(
                                    text = "${getString(R.string.ui_hotspot_link)} · $wifiEp",
                                    icon = Icons.Rounded.Wifi,
                                    tone = UiTone.OK,
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            TextButton(
                                onClick = {
                                    qrLegacy = !qrLegacy
                                    app.keys.openPairingCurrent()?.let { drawQr(it) }
                                    tick++
                                },
                            ) {
                                Text(
                                    text = getString(if (qrLegacy) R.string.pair_new_code else R.string.ui_pair_old_app),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colorResource(R.color.accent),
                                )
                            }
                        } else {
                            if (qrUntil != 0L) {
                                qrUntil = 0L
                                qrBitmap = null
                            }
                            Spacer(Modifier.height(8.dp))
                            SimIconBadge(icon = Icons.Rounded.QrCode2, tone = UiTone.NEUTRAL, size = 56.dp, iconSize = 28.dp)
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = getString(R.string.ui_code_expired),
                                style = MaterialTheme.typography.titleMedium,
                                color = colorResource(R.color.text),
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = getString(R.string.ui_code_expired_sub),
                                style = MaterialTheme.typography.bodySmall,
                                color = colorResource(R.color.muted),
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }

                SimCard(padding = PaddingValues(16.dp)) {
                    SimSectionHeader(getString(R.string.ui_paired_devices_title))
                    if (centrals.isEmpty()) {
                        Text(
                            text = getString(R.string.ui_no_devices),
                            style = MaterialTheme.typography.bodySmall,
                            color = colorResource(R.color.muted),
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    } else {
                        val live = app.hub.targets()
                        centrals.forEachIndexed { idx, c ->
                            val conn = live.firstOrNull { it.peerKey.contentEquals(c.key) }
                            val on = conn != null
                            val sub = if (on) {
                                val tLabel = if (conn!!.transport.label == "wifi") getString(R.string.ui_transport_wifi) else getString(R.string.state_connected)
                                tLabel
                            } else getString(R.string.ui_not_nearby)
                            SimRow(
                                icon = if (c.kind == "iphone") Icons.Rounded.Smartphone else Icons.Rounded.Devices,
                                tone = if (on) UiTone.OK else UiTone.NEUTRAL,
                                title = c.name,
                                subtitle = sub,
                                showDividerAbove = idx > 0,
                                trailing = {
                                    TextButton(onClick = { unpair(c) }) {
                                        Text(getString(R.string.unpair), color = colorResource(R.color.accent))
                                    }
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            if (!activeQr) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    SimPrimaryButton(text = getString(R.string.ui_new_code)) {
                        showCode()
                        tick++
                    }
                }
            }
        }
    }

    @Composable
    private fun SuccessView(name: String) {
        val linked = app.hub.targets().isNotEmpty()
        val helperUp = SharedActions.helperRunning(app)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(40.dp))
            SimIconBadge(icon = Icons.Rounded.CheckCircle, tone = UiTone.OK, size = 80.dp, iconSize = 44.dp)
            Spacer(Modifier.height(20.dp))
            Text(
                text = getString(R.string.ui_all_set),
                style = MaterialTheme.typography.headlineMedium,
                color = colorResource(R.color.text),
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = getString(R.string.ui_all_set_body),
                style = MaterialTheme.typography.bodyMedium,
                color = colorResource(R.color.muted),
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            SimCard(padding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
                SimRow(
                    icon = Icons.Rounded.Smartphone,
                    tone = if (linked) UiTone.OK else UiTone.NEUTRAL,
                    title = name,
                    trailing = {
                        Text(
                            getString(if (linked) R.string.state_connected else R.string.ui_paired),
                            style = MaterialTheme.typography.bodySmall,
                            color = colorResource(R.color.muted),
                        )
                    },
                )
                SimRow(
                    icon = Icons.Rounded.Mic,
                    tone = if (helperUp) UiTone.OK else UiTone.WARN,
                    title = getString(R.string.ui_call_audio),
                    showDividerAbove = true,
                    trailing = {
                        Text(
                            getString(if (helperUp) R.string.ui_audio_working else R.string.ui_audio_stopped),
                            style = MaterialTheme.typography.bodySmall,
                            color = colorResource(R.color.muted),
                        )
                    },
                )
                SimRow(
                    icon = Icons.Rounded.Lock,
                    tone = UiTone.OK,
                    title = getString(R.string.ui_encryption),
                    showDividerAbove = true,
                    trailing = {
                        Text(
                            getString(R.string.ui_end_to_end),
                            style = MaterialTheme.typography.bodySmall,
                            color = colorResource(R.color.muted),
                        )
                    },
                )
            }
            Spacer(Modifier.weight(1f))
            SimPrimaryButton(text = getString(R.string.ui_done)) { finish() }
        }
    }

    private fun unpair(c: Keys.Central) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.unpair_confirm_named, c.name))
            .setPositiveButton(R.string.unpair) { _, _ ->
                app.keys.removeCentral(c.key)
                app.hub.conns.filter { it.peerKey.contentEquals(c.key) }.forEach { it.close("unpaired") }
                pairedAtOpen = app.keys.centrals().size
                tick++
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
