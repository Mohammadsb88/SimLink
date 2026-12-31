package app.tether.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.telecom.CallAudioState
import android.text.format.DateUtils
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.HeadsetMic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.SwapCalls
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tether.R
import app.tether.TetherApp
import app.tether.core.CallInfo
import app.tether.telecom.CallRegistry
import app.tether.telecom.CallScreen
import app.tether.ui.compose.SimLinkTheme
import app.tether.ui.compose.UiTone
import app.tether.ui.compose.toneColor

/**
 * In-call screen in Jetpack Compose: gradient backdrop, contact portrait/monogram,
 * live timer, call-waiting actions, bridged-to-iPhone mode, and DTMF keypad.
 */
class CallActivity : ComponentActivity() {
    private val main = Handler(Looper.getMainLooper())
    private val simLabels by lazy {
        runCatching { (application as TetherApp).sims.sims().associate { it.optInt("sub") to it.optString("name") } }.getOrDefault(emptyMap())
    }
    private var lookedUp: String? = null
    private var lookedUpName by mutableStateOf<String?>(null)
    private var portraitBitmap by mutableStateOf<Bitmap?>(null)
    private var shownCid: String? = null
    private var digits by mutableStateOf("")
    private var keypad by mutableStateOf(false)
    private var proximity: PowerManager.WakeLock? = null
    private var started = false
    private var uiTick by mutableIntStateOf(0)
    private val tick = Runnable { refresh() }

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(Language.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        if (android.os.Build.VERSION.SDK_INT < 27) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        handle(intent)
        setContent {
            SimLinkTheme {
                val _t = uiTick
                CallScreenView()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent) {
        val cid = i.getStringExtra("cid")
        when (i.getStringExtra("action")) {
            "answer" -> cid?.let(CallRegistry::answer)
            "decline" -> cid?.let(CallRegistry::reject)
            "end" -> cid?.let(CallRegistry::end)
        }
        if (i.getBooleanExtra("keypad", false)) {
            keypad = true
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        refresh()
    }

    override fun onStop() {
        started = false
        main.removeCallbacks(tick)
        proximity(false)
        super.onStop()
    }

    private fun hub() = runCatching { (application as TetherApp).hub }.getOrNull()

    private fun refresh() {
        main.removeCallbacks(tick)
        if (!started) return
        val calls = CallRegistry.list()
        val call = CallScreen.main(calls)
        if (call == null) {
            proximity(false)
            finish()
            return
        }
        if (intent?.getBooleanExtra("auto", false) == true && hub()?.showsCallScreen() == false) {
            finish()
            return
        }
        val onPhone = hub()?.callOnPhone() ?: true
        val audio = CallRegistry.audioNow()
        if (call.cid != shownCid) {
            shownCid = call.cid
            digits = ""
            if (call.state == "ringing") keypad = false
        }
        if (lookedUp != call.num) {
            lookedUp = call.num
            lookedUpName = null
            portraitBitmap = null
            if (call.num.isNotBlank()) {
                Thread {
                    val repo = (application as TetherApp).contacts
                    val name = repo.nameFor(call.num)
                    val image = repo.callerPhoto(call.num)
                    main.post {
                        if (!isDestroyed && lookedUp == call.num) {
                            lookedUpName = name
                            portraitBitmap = image
                        }
                    }
                }.start()
            }
        }
        proximity(CallScreen.proximity(onPhone, call.state, audio?.route) && !keypad)
        uiTick++
        main.postDelayed(tick, 500)
    }

    private fun soon() {
        main.removeCallbacks(tick)
        main.postDelayed(tick, 200)
    }

    private fun nameOf(c: CallInfo, looked: String?) =
        c.name ?: looked ?: if (c.num.isEmpty()) getString(R.string.unknown_caller) else displayNumber(c.num)

    private fun stateText(s: String) = when (s) {
        "ringing" -> R.string.call_incoming
        "dialing", "connecting" -> R.string.call_outgoing
        "holding" -> R.string.call_holding
        "ended" -> R.string.call_ended
        else -> R.string.call_active
    }

    private fun stateLine(c: CallInfo, onPhone: Boolean): String {
        var s = getString(if (c.alerting == true && c.state == "dialing") R.string.network_ringing else stateText(c.state))
        c.sub?.let { simLabels[it] }?.takeIf { it.isNotBlank() }?.let { s += " · $it" }
        val since = c.since
        if (c.state == "active" && since != null && since > 0) {
            s += " · " + DateUtils.formatElapsedTime(((System.currentTimeMillis() - since) / 1000).coerceAtLeast(0))
        }
        if (!onPhone && c.state != "ringing") hub()?.callClientName()?.let { s += " · " + getString(R.string.call_on_client, it) }
        return s
    }

    @Composable
    private fun CallScreenView() {
        if (uiTick < 0) return
        val calls = CallRegistry.list()
        val call = CallScreen.main(calls)
        val other = call?.let { CallScreen.other(calls, it) }
        val onPhone = hub()?.callOnPhone() ?: true
        val audio = CallRegistry.audioNow()

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            colorResource(R.color.accent_dim).copy(alpha = 0.45f),
                            colorResource(R.color.background),
                            colorResource(R.color.background),
                        ),
                    ),
                )
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            if (call != null) {
                val displayName = nameOf(call, if (lookedUp == call.num) lookedUpName else null)
                val needsSim = CallRegistry.needsAccount(call.cid)

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    // Caller Header
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(Modifier.height(16.dp))
                        AnimatedVisibility(visible = !keypad, enter = fadeIn(), exit = fadeOut()) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                val bmp = portraitBitmap
                                if (bmp != null) {
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(96.dp)
                                            .clip(CircleShape)
                                            .border(2.dp, colorResource(R.color.accent).copy(alpha = 0.5f), CircleShape),
                                    )
                                    Spacer(Modifier.height(16.dp))
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(84.dp)
                                            .clip(CircleShape)
                                            .background(colorResource(R.color.surface_elevated))
                                            .border(1.5.dp, colorResource(R.color.accent).copy(alpha = 0.4f), CircleShape),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        val initial = displayName.firstOrNull { it.isLetter() }?.uppercaseChar()?.toString()
                                        if (initial != null) {
                                            Text(initial, style = MaterialTheme.typography.headlineMedium, color = colorResource(R.color.accent))
                                        } else {
                                            Icon(Icons.Rounded.PhoneInTalk, contentDescription = null, tint = colorResource(R.color.accent), modifier = Modifier.size(34.dp))
                                        }
                                    }
                                    Spacer(Modifier.height(16.dp))
                                }
                            }
                        }

                        Text(
                            text = displayName,
                            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 28.sp),
                            color = colorResource(R.color.text),
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = stateLine(call, onPhone),
                            style = MaterialTheme.typography.bodyLarge,
                            color = colorResource(R.color.muted),
                            textAlign = TextAlign.Center,
                        )
                        if (other != null) {
                            Spacer(Modifier.height(8.dp))
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = colorResource(R.color.surface),
                                border = BorderStroke(1.dp, colorResource(R.color.surface_border)),
                            ) {
                                Text(
                                    text = getString(R.string.call_second, nameOf(other, null), getString(stateText(other.state))),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colorResource(R.color.muted),
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                        if (keypad && digits.isNotEmpty()) {
                            Spacer(Modifier.height(12.dp))
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Text(
                                    text = digits,
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = colorResource(R.color.accent),
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(20.dp))

                    // Call Controls
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        val cid = call.cid
                        when {
                            needsSim -> {
                                Text(
                                    text = getString(R.string.call_choose_sim),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = colorResource(R.color.text),
                                )
                                val sims = runCatching { (application as TetherApp).sims.sims() }.getOrDefault(emptyList())
                                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                    sims.forEach { s ->
                                        RoundAction(
                                            label = s.optString("name"),
                                            icon = Icons.Rounded.SimCard,
                                            tone = UiTone.OK,
                                            size = 84.dp,
                                        ) {
                                            CallRegistry.selectAccount(cid, s.optInt("sub"))
                                            soon()
                                        }
                                    }
                                }
                                RoundAction(label = getString(R.string.end_call), icon = Icons.Rounded.CallEnd, tone = UiTone.BAD, size = 84.dp) {
                                    CallRegistry.end(cid)
                                    soon()
                                }
                            }

                            call.state == "ringing" -> {
                                val answers = CallScreen.answers(call, other)
                                val sz = if (answers.size > 1) 80.dp else 90.dp
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RoundAction(label = getString(R.string.decline), icon = Icons.Rounded.CallEnd, tone = UiTone.BAD, size = sz) {
                                        CallRegistry.reject(cid)
                                        soon()
                                    }
                                    answers.forEach { a ->
                                        val (label, tone) = when (a) {
                                            CallScreen.Answer.ANSWER -> getString(R.string.answer) to UiTone.OK
                                            CallScreen.Answer.HOLD_AND_ANSWER -> getString(R.string.call_hold_answer) to UiTone.OK
                                            CallScreen.Answer.END_AND_ANSWER -> getString(R.string.call_end_answer) to UiTone.WARN
                                        }
                                        RoundAction(label = label, icon = Icons.Rounded.Call, tone = tone, size = sz) {
                                            if (a == CallScreen.Answer.END_AND_ANSWER) CallRegistry.endActiveAndAnswer(cid)
                                            else CallRegistry.answer(cid)
                                            soon()
                                        }
                                    }
                                }
                                val replies = CallRegistry.replies(cid)
                                if (replies.isNotEmpty()) {
                                    TextButton(
                                        onClick = {
                                            AlertDialog.Builder(this@CallActivity)
                                                .setTitle(R.string.decline_text)
                                                .setItems(replies.toTypedArray()) { _, i -> CallRegistry.declineWithText(cid, replies[i]) }
                                                .setNegativeButton(android.R.string.cancel, null)
                                                .show()
                                        },
                                    ) {
                                        Text(getString(R.string.decline_text), color = colorResource(R.color.accent))
                                    }
                                }
                            }

                            !onPhone -> {
                                val speaker = audio?.route == CallAudioState.ROUTE_SPEAKER
                                Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                                    ToggleAction(
                                        label = getString(R.string.speaker),
                                        icon = Icons.Rounded.VolumeUp,
                                        active = speaker,
                                    ) {
                                        CallRegistry.speaker(!speaker)
                                        soon()
                                    }
                                    RoundAction(label = getString(R.string.end_call), icon = Icons.Rounded.CallEnd, tone = UiTone.BAD, size = 78.dp) {
                                        CallRegistry.end(cid)
                                        soon()
                                    }
                                }
                            }

                            keypad -> {
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        listOf("123", "456", "789", "*0#").forEach { line ->
                                            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                                line.forEach { d ->
                                                    Box(
                                                        modifier = Modifier
                                                            .size(68.dp)
                                                            .clip(CircleShape)
                                                            .background(colorResource(R.color.surface))
                                                            .border(1.dp, colorResource(R.color.surface_border), CircleShape)
                                                            .clickable {
                                                                if (CallRegistry.dtmf(cid, d)) digits += d
                                                            },
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        Text(
                                                            text = d.toString(),
                                                            style = MaterialTheme.typography.titleLarge.copy(fontSize = 24.sp),
                                                            color = colorResource(R.color.text),
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                                    ToggleAction(label = getString(R.string.call_keypad_hide), icon = Icons.Rounded.Dialpad, active = false) {
                                        keypad = false
                                        digits = ""
                                    }
                                    RoundAction(label = getString(R.string.end_call), icon = Icons.Rounded.CallEnd, tone = UiTone.BAD, size = 72.dp) {
                                        CallRegistry.end(cid)
                                        soon()
                                    }
                                }
                            }

                            else -> {
                                val muted = audio?.muted == true
                                val mask = audio?.mask ?: 0
                                val route = audio?.route ?: CallScreen.PHONE
                                val (routeLabel, routeIcon, routeOn) = if (CallScreen.cycles(mask)) {
                                    val lbl = when (route) {
                                        CallAudioState.ROUTE_SPEAKER -> getString(R.string.speaker)
                                        CallAudioState.ROUTE_BLUETOOTH -> getString(R.string.call_route_bluetooth)
                                        CallAudioState.ROUTE_WIRED_HEADSET -> getString(R.string.call_route_headset)
                                        else -> getString(R.string.call_route_phone)
                                    }
                                    val ic = when (route) {
                                        CallAudioState.ROUTE_BLUETOOTH -> Icons.Rounded.BluetoothAudio
                                        CallAudioState.ROUTE_WIRED_HEADSET -> Icons.Rounded.HeadsetMic
                                        else -> Icons.Rounded.VolumeUp
                                    }
                                    Triple(lbl, ic, route != CallAudioState.ROUTE_EARPIECE)
                                } else {
                                    Triple(getString(R.string.speaker), Icons.Rounded.VolumeUp, route == CallAudioState.ROUTE_SPEAKER)
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                    ToggleAction(label = getString(R.string.call_mute), icon = Icons.Rounded.MicOff, active = muted) {
                                        CallRegistry.mute(!muted)
                                        soon()
                                    }
                                    ToggleAction(
                                        label = getString(R.string.call_keypad),
                                        icon = Icons.Rounded.Dialpad,
                                        active = false,
                                        enabled = call.state == "active",
                                    ) { keypad = true }
                                    ToggleAction(label = routeLabel, icon = routeIcon, active = routeOn) {
                                        if (CallScreen.cycles(mask)) CallRegistry.route(CallScreen.nextRoute(route, mask))
                                        else CallRegistry.speaker(!routeOn)
                                        soon()
                                    }
                                }

                                val hasHold = CallScreen.canHold(call, other)
                                val hasSwap = CallScreen.canSwap(call, other)
                                if (hasHold || hasSwap) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                        if (hasHold) {
                                            val held = call.state == "holding"
                                            ToggleAction(
                                                label = getString(if (held) R.string.call_resume else R.string.call_hold),
                                                icon = if (held) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                                active = held,
                                            ) {
                                                CallRegistry.hold(cid, !held)
                                                soon()
                                            }
                                        }
                                        if (hasSwap && other != null) {
                                            ToggleAction(label = getString(R.string.call_swap), icon = Icons.Rounded.SwapCalls, active = false) {
                                                CallRegistry.hold(other.cid, false)
                                                soon()
                                            }
                                        }
                                    }
                                }

                                Spacer(Modifier.height(6.dp))
                                RoundAction(label = getString(R.string.end_call), icon = Icons.Rounded.CallEnd, tone = UiTone.BAD, size = 80.dp) {
                                    CallRegistry.end(cid)
                                    soon()
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }

    @Composable
    private fun RoundAction(
        label: String,
        icon: ImageVector,
        tone: UiTone,
        size: Dp = 84.dp,
        onClick: () -> Unit,
    ) {
        val c = toneColor(tone)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(size)
                    .clip(CircleShape)
                    .background(c)
                    .clickable(onClick = onClick),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = label, tint = colorResource(R.color.text), modifier = Modifier.size(30.dp))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = colorResource(R.color.text),
                textAlign = TextAlign.Center,
            )
        }
    }

    @Composable
    private fun ToggleAction(
        label: String,
        icon: ImageVector,
        active: Boolean,
        enabled: Boolean = true,
        onClick: () -> Unit,
    ) {
        val bg = if (active) colorResource(R.color.accent) else colorResource(R.color.surface)
        val fg = if (active) colorResource(R.color.background) else if (enabled) colorResource(R.color.text) else colorResource(R.color.muted)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(bg)
                    .border(1.dp, if (active) colorResource(R.color.accent) else colorResource(R.color.surface_border), CircleShape)
                    .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = label, tint = fg, modifier = Modifier.size(26.dp))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) colorResource(R.color.text) else colorResource(R.color.muted),
                textAlign = TextAlign.Center,
            )
        }
    }

    private fun proximity(on: Boolean) {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (on) {
            if (proximity == null && pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                proximity = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "Tether:call-proximity").apply { setReferenceCounted(false) }
            }
            proximity?.takeIf { !it.isHeld }?.acquire(3 * 60 * 60 * 1000L)
        } else {
            proximity?.takeIf { it.isHeld }?.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
        }
    }
}

/** The number grouped for display by the SIM / network country ("+98 912 345 6789"); unchanged when Android cannot. */
internal fun Activity.displayNumber(n: String): String {
    val tm = getSystemService(android.telephony.TelephonyManager::class.java)
    val iso = (tm?.simCountryIso?.takeIf { it.isNotBlank() } ?: tm?.networkCountryIso?.takeIf { it.isNotBlank() }
        ?: java.util.Locale.getDefault().country).uppercase()
    return android.telephony.PhoneNumberUtils.formatNumber(n, iso) ?: n
}
