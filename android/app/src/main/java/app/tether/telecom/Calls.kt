package app.tether.telecom

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import app.tether.R
import app.tether.TetherApp
import app.tether.core.CallInfo
import app.tether.core.OldAndroid
import app.tether.link.LinkLog
import app.tether.ui.CallActivity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Which call a client's end / reject means: its own id; else, for an id this process never knew (the app
 * restarted mid-call), the only call there is; never another call when the id belongs to a call that ended here.
 */
fun <C> chooseCall(cid: String, calls: Map<String, C>, ended: Set<String>): C? =
    calls[cid] ?: if (cid in ended) null else calls.values.singleOrNull()

/**
 * Calls and their ids. Only [register] adds a call; looking an id up never does. Until 1.3.0 the lookup added any call
 * it did not know: Android delivers a call's state and details callbacks through posted messages, and one that came
 * after onCallRemoved put the ended call back under a new id, where nothing ever removed it (Galaxy A54, 2026-11-29: a
 * call "still going" hours later, the phone's no-call-audio notice and its helper restarts with it).
 */
class CallTable<C : Any>(private val newId: () -> String) {
    private val byId = ConcurrentHashMap<String, C>()
    private val ids = ConcurrentHashMap<C, String>()

    @Synchronized fun register(c: C): String = ids[c] ?: newId().also { ids[c] = it; byId[it] = c }
    fun idOf(c: C): String? = ids[c]
    operator fun get(id: String): C? = byId[id]
    val byIds: Map<String, C> get() = byId
    fun values(): List<C> = byId.values.toList()
    @Synchronized fun remove(c: C): String? = ids.remove(c)?.also { byId.remove(it) }

    /** Removes every call Android no longer has ([live]): returns them with their ids. */
    @Synchronized fun pruneTo(live: Collection<C>): List<Pair<C, String>> {
        val keep = live.toSet()
        return ids.entries.filter { it.key !in keep }.map { it.key to it.value }.onEach { remove(it.first) }
    }
}

/** Tracks live calls (from our InCallService) and executes call actions coming from the iPhone. */
object CallRegistry {
    const val TAG = "Tether"
    private val table = CallTable<Call> { UUID.randomUUID().toString().substring(0, 8) }
    /** Ids of calls already removed, for a late callback's or a screen's last look (never re-added). */
    private val goneIds = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Call, String>())
    private val listeners = CopyOnWriteArrayList<(CallInfo) -> Unit>()
    @Volatile var service: TetherInCallService? = null
    @Volatile var companionService: TetherCompanionInCallService? = null
    private val anyService: InCallService? get() = service ?: companionService
    private val main = Handler(Looper.getMainLooper())
    private val actionExec = Executors.newSingleThreadExecutor { r -> Thread(r, "call-actions").apply { isDaemon = true } }
    lateinit var app: TetherApp

    /**
     * Fallback call tracking via TelephonyCallback + PHONE_STATE broadcast + TelecomManager when neither
     * [TetherInCallService] (default dialer) nor [TetherCompanionInCallService] is bound by Android.
     */
    private class FallbackCall(
        val cid: String,
        @Volatile var num: String,
        @Volatile var name: String?,
        @Volatile var state: String,
        val dir: String,
        val sub: Int?,
        @Volatile var since: Long? = null,
        @Volatile var alerting: Boolean? = null,
    ) {
        fun toInfo() = CallInfo(cid, num, name, state, dir, sub, since, null, false, null, alerting)
    }

    private val fallback = ConcurrentHashMap<String, FallbackCall>()
    private val fallbackBySub = ConcurrentHashMap<Int, FallbackCall>()
    private val subCallbacks = ConcurrentHashMap<Int, Pair<TelephonyManager, Any>>()
    private var subChangedListener: SubscriptionManager.OnSubscriptionsChangedListener? = null
    private var phoneStateReceiver: BroadcastReceiver? = null
    @Volatile private var lastDial: Triple<String, Int?, Long>? = null
    @Volatile private var lastIncoming: Pair<String, Long>? = null

    fun addListener(l: (CallInfo) -> Unit) { listeners.add(l) }

    /** The id of a call this registry knows (or knew); never adds the call. */
    fun cidOf(c: Call): String = table.idOf(c) ?: goneIds[c] ?: "gone"

    /** Whether [c] is a call this registry tracks now (a late callback for a removed call is not). */
    fun isTracked(c: Call): Boolean = table.idOf(c) != null

    fun list(): List<CallInfo> {
        prune()
        val telecomCalls = table.values()
        if (telecomCalls.isNotEmpty() || anyService != null) return telecomCalls.map(::info)
        return fallback.values.map { it.toInfo() }
    }

    /** Exactly this call (no "the only call" fallback), and only on Tether's own test line: what a test client may touch. */
    fun isTestCall(ctx: android.content.Context, cid: String): Boolean =
        table[cid]?.details?.accountHandle == TestConnectionService.handle(ctx)

    fun active(): List<Call> { prune(); return table.values() }

    fun hasActiveCall(): Boolean =
        active().any { it.stateCompat() == Call.STATE_ACTIVE } ||
            (anyService == null && fallback.values.any { it.state == "active" })

    /**
     * Audio is bridged while a call is active or on hold, and also while an outgoing call is dialing,
     * so the iPhone hears the network's ringback.
     */
    fun wantsAudio(): Boolean = active().any {
        when (it.stateCompat()) {
            Call.STATE_ACTIVE, Call.STATE_HOLDING -> true
            Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_PULLING_CALL -> it.isOutgoing()
            else -> false
        }
    } || (anyService == null && fallback.values.any {
        it.state == "active" || it.state == "holding" || (it.dir == "out" && it.state in setOf("dialing", "connecting"))
    })

    fun anyCallCount(): Int {
        prune()
        val n = table.values().size
        return if (n > 0 || anyService != null) n else fallback.size
    }

    fun hasAnyCall(): Boolean = anyCallCount() > 0

    internal fun added(c: Call) {
        if (isTracked(c)) return
        clearFallbackSilently()
        table.register(c)
        c.registerCallback(callback)
        publish(c)
    }

    private fun clearFallbackSilently() {
        fallback.clear()
        fallbackBySub.clear()
    }

    internal fun removed(c: Call) {
        c.unregisterCallback(callback)
        // Calls never registered (blocked callers, other apps' VoIP calls) end without telling anyone.
        val cid = table.remove(c) ?: run { firstOutgoing.remove(c); return }
        ended(c, cid)
    }

    private fun ended(c: Call, cid: String) {
        goneIds[c] = cid
        endedIds.add(cid)
        listeners.forEach { it(info(c, cid).copy(state = "ended")) }
        firstOutgoing.remove(c)
        progress.forget(cid)
    }

    /** Whether the far end of each outgoing call rings (`alerting` in its state). */
    internal val progress = CallProgress()

    private val dialingStates = setOf(Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_PULLING_CALL)

    private fun onTestLine(c: Call) = runCatching { c.details.accountHandle == TestConnectionService.handle(app) }.getOrDefault(false)

    /** The outgoing call still dialing, on a SIM or on the test line ([testLine]); null when there is none or several. */
    private fun dialingOut(testLine: Boolean): Call? =
        active().singleOrNull { it.isOutgoing() && it.stateCompat() in dialingStates && onTestLine(it) == testLine }

    /**
     * The helper's precise call state (INFO `precise` `{sub, fg, …}`): a SIM's foreground call changed. "alerting" (the
     * far end rings) and "dialing" mark the outgoing SIM call; its state goes out again when its `alerting` changed.
     */
    fun precise(p: org.json.JSONObject) = main.post {
        val fg = p.optString("fg")
        val sub = if (p.has("sub")) p.optInt("sub", -1).takeIf { it >= 0 } else null
        noteProgress(dialingOut(testLine = false), fg, early = true)
        if (anyService == null && table.values().isEmpty()) {
            val fb = (sub?.let { fallbackBySub[it] } ?: fallback.values.singleOrNull())
            if (fb != null) {
                when (fg) {
                    "alerting" -> if (fb.dir == "out" && fb.state == "dialing" && fb.alerting != true) {
                        fb.alerting = true
                        emitFallback(fb)
                    }
                    "active" -> if (fb.state != "active") {
                        fb.state = "active"
                        if (fb.since == null) fb.since = System.currentTimeMillis()
                        emitFallback(fb)
                    }
                    "holding" -> if (fb.state != "holding") {
                        fb.state = "holding"
                        emitFallback(fb)
                    }
                }
            }
        }
    }

    /** The test line's stand-in for the network's progress (debug hooks only): [fg] for its outgoing call. */
    fun testProgress(fg: String) = main.post { noteProgress(dialingOut(testLine = true), fg, early = false) }

    private fun noteProgress(c: Call?, fg: String, early: Boolean) {
        val cid = c?.let { table.idOf(it) }
        if (cid == null && !early) return
        if (progress.note(cid, fg, android.os.SystemClock.elapsedRealtime()) && c != null && cid != null) {
            LinkLog.add("call $cid: " + if (fg == "alerting") "the far end rings (alerting)" else "the network dials (precise state $fg)")
            publish(c)
        }
    }

    /**
     * Drops calls Android no longer has: the in-call service's own list is the truth (no service bound: Telecom has no
     * calls). A safety net behind [removed], so a missed removal can never leave a call "going" for hours.
     */
    private fun prune() {
        // Read off the main thread too (audio control): a list Telecom changes meanwhile is skipped, not trusted.
        val live = runCatching { anyService?.calls?.toList() ?: emptyList() }.getOrNull() ?: return
        for ((c, cid) in table.pruneTo(live)) {
            Log.w(TAG, "call $cid is gone from Android without a removal: ended")
            runCatching { c.unregisterCallback(callback) }
            ended(c, cid)
        }
    }

    /** Before Android 10: whether each call is outgoing, fixed by the state it was first seen in (see [isOutgoing]). */
    private val firstOutgoing = ConcurrentHashMap<Call, Boolean>()
    internal fun firstSeenOutgoing(c: Call): Boolean = firstOutgoing.getOrPut(c) { OldAndroid.outgoingFromFirstState(c.stateCompat()) }

    /** Ids of calls that ended in this process: a late end / reject for one of them must not hit another call. */
    private val endedIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = publish(call)
        override fun onDetailsChanged(call: Call, details: Call.Details) = publish(call)
    }

    private fun publish(c: Call) {
        if (!isTracked(c)) return   // a callback posted before the call was removed (see CallTable)
        val i = info(c)
        listeners.forEach { it(i) }
    }

    fun stateName(s: Int) = when (s) {
        Call.STATE_RINGING -> "ringing"
        Call.STATE_DIALING, Call.STATE_PULLING_CALL -> "dialing"
        Call.STATE_ACTIVE -> "active"
        Call.STATE_HOLDING -> "holding"
        Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING -> "ended"
        else -> "connecting"
    }

    fun info(c: Call, cid: String = cidOf(c)): CallInfo {
        val d = c.details
        val num = d.handle?.schemeSpecificPart ?: ""
        // No contacts query here: this runs on the ring path. The iPhone resolves names from its synced contacts.
        val name = (if (Build.VERSION.SDK_INT >= 30) d.contactDisplayName else null)?.takeIf { it.isNotBlank() } ?: d.callerDisplayName?.takeIf { it.isNotBlank() }
        val dir = if (c.isOutgoing()) "out" else "in"
        val state = c.stateCompat()
        val alerting = progress.alerting(cid, c.isOutgoing() && state in dialingStates, android.os.SystemClock.elapsedRealtime(),
            adoptEarly = !onTestLine(c))
        return CallInfo(cid, num, name, stateName(state), dir, app.sims.subFor(d.accountHandle),
            d.connectTimeMillis.takeIf { it > 0 }, d.disconnectCause?.reason?.takeIf { it.isNotBlank() },
            d.can(Call.Details.CAPABILITY_HOLD), d.disconnectCause?.let { CallTone.of(it.tone) }, alerting)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun answer(cid: String): Boolean {
        table[cid]?.let {
            it.answer(VideoProfile.STATE_AUDIO_ONLY)
            return true
        }
        val fb = fallback[cid] ?: fallback.values.firstOrNull { it.state == "ringing" && cid !in endedIds } ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !::app.isInitialized) return false
        if (app.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "fallback answer: ANSWER_PHONE_CALLS not granted")
            return false
        }
        val tm = app.getSystemService(TelecomManager::class.java) ?: return false
        actionExec.execute {
            for (attempt in 0 until 8) {
                runCatching { tm.acceptRingingCall() }
                if (attempt > 0) Thread.sleep(250)
                if (fb.state != "ringing" || !fallback.containsKey(fb.cid)) break
                if (attempt == 0) Thread.sleep(250)
            }
        }
        return true
    }

    /** The call for an id from a client; if the id is unknown (e.g. the Android phone app restarted) but only one call exists, that one. */
    private fun callFor(cid: String): Call? = chooseCall(cid, table.byIds, endedIds)?.also { if (table[cid] == null) Log.w(TAG, "call $cid unknown, using the only call") }

    /** Reject a ringing call; a call that is no longer ringing is ended instead (the client's view was late). */
    fun replies(cid: String): List<String> = table[cid]?.takeIf {
        it.stateCompat() == Call.STATE_RINGING && it.details.can(Call.Details.CAPABILITY_RESPOND_VIA_TEXT)
    }?.cannedTextResponses.orEmpty().filter { it.isNotBlank() }

    fun declineWithText(cid: String, reply: String) {
        val call = table[cid] ?: return
        if (reply in replies(cid) && call.stateCompat() == Call.STATE_RINGING) call.reject(true, reply)
    }

    fun reject(cid: String): Boolean {
        val c = callFor(cid)
        if (c != null) {
            if (c.stateCompat() == Call.STATE_RINGING) c.reject(false, null) else c.disconnect()
            return true
        }
        return endFallback(cid)
    }

    /** End a call; a call still ringing is rejected (disconnect would only silence it on some builds). */
    fun end(cid: String): Boolean {
        val c = callFor(cid)
        if (c != null) {
            if (c.stateCompat() == Call.STATE_RINGING) c.reject(false, null) else c.disconnect()
            Log.i(TAG, "end requested for $cid (${stateName(c.stateCompat())})")
            return true
        }
        return endFallback(cid)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun endFallback(cid: String): Boolean {
        val fb = chooseCall(cid, fallback, endedIds) ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !::app.isInitialized) return false
        if (app.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "fallback end: ANSWER_PHONE_CALLS not granted")
            return false
        }
        val tm = app.getSystemService(TelecomManager::class.java) ?: return false
        actionExec.execute {
            for (attempt in 0 until 6) {
                val ok = runCatching { tm.endCall() }.getOrDefault(false)
                if (ok || !fallback.containsKey(fb.cid)) break
                Thread.sleep(200)
            }
        }
        Log.i(TAG, "fallback end requested for ${fb.cid}")
        return true
    }

    fun hold(cid: String, on: Boolean) = table[cid]?.let { if (on) it.hold() else it.unhold() } != null

    fun dtmf(cid: String, digit: Char): Boolean {
        val c = table[cid] ?: table.values().firstOrNull { it.stateCompat() == Call.STATE_ACTIVE } ?: return false
        if (digit !in "0123456789*#") return false
        c.playDtmfTone(digit)
        main.postDelayed({ c.stopDtmfTone() }, 180)
        return true
    }

    fun mute(on: Boolean): Boolean {
        val s = anyService
        if (s != null) { s.setMuted(on); return true }
        if (!::app.isInitialized) return false
        return runCatching {
            app.getSystemService(AudioManager::class.java).isMicrophoneMute = on
            true
        }.getOrDefault(false)
    }

    fun isMuted(): Boolean {
        val s = anyService
        if (s != null) return s.callAudioState?.isMuted == true
        return if (::app.isInitialized) runCatching { app.getSystemService(AudioManager::class.java).isMicrophoneMute }.getOrDefault(false) else false
    }

    fun speaker(on: Boolean) =
        anyService?.setAudioRoute(if (on) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_WIRED_OR_EARPIECE) != null

    /** The calls' audio now: its route, the routes Telecom offers and the microphone mute; null without a bound service. */
    class AudioNow(val route: Int, val mask: Int, val muted: Boolean)
    fun audioNow(): AudioNow? = anyService?.callAudioState?.let { AudioNow(it.route, it.supportedRouteMask, it.isMuted) }

    /** Earpiece / wired headset, speaker or Bluetooth ([CallScreen.routes]). */
    fun route(r: Int) = anyService?.setAudioRoute(r) != null

    /** Telecom waits for the phone app to pick the SIM for this outgoing call (dual SIM set to "ask every time"). */
    fun needsAccount(cid: String): Boolean = table[cid]?.stateCompat() == Call.STATE_SELECT_PHONE_ACCOUNT

    /** The SIM ([sub]) for a call waiting for one ([needsAccount]). */
    fun selectAccount(cid: String, sub: Int): Boolean {
        val c = table[cid] ?: return false
        val h = app.sims.accountFor(sub) ?: return false
        c.phoneAccountSelected(h, false)
        return true
    }

    /**
     * Call waiting, "end and answer": ends the active call(s), then answers [cid] once they are gone (answering at once
     * would put the active call on hold instead), or after 2 s at the latest. Runs on the main thread.
     */
    fun endActiveAndAnswer(cid: String): Boolean {
        val ringing = table[cid] ?: return false
        val others = table.values().filter { it !== ringing && it.stateCompat() in setOf(Call.STATE_ACTIVE, Call.STATE_DIALING, Call.STATE_CONNECTING) }
        if (others.isEmpty()) return answer(cid)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchers = ArrayList<Pair<Call, Call.Callback>>()
        val go = Runnable {
            if (!done.compareAndSet(false, true)) return@Runnable
            watchers.forEach { (c, cb) -> runCatching { c.unregisterCallback(cb) } }
            if (isTracked(ringing) && ringing.stateCompat() == Call.STATE_RINGING) ringing.answer(VideoProfile.STATE_AUDIO_ONLY)
        }
        for (o in others) {
            val cb = object : Call.Callback() {
                override fun onStateChanged(call: Call, state: Int) {
                    if (others.all { it.stateCompat() == Call.STATE_DISCONNECTED || !isTracked(it) }) main.post(go)
                }
            }
            o.registerCallback(cb, main)
            watchers.add(o to cb)
        }
        others.forEach { it.disconnect() }
        main.postDelayed(go, 2000)
        Log.i(TAG, "end and answer: ${others.size} call(s) ended for $cid")
        return true
    }

    /** Places a real cellular call. [dryRun] validates without dialing. */
    @SuppressLint("MissingPermission")
    fun dial(ctx: Context, number: String, sub: Int?, dryRun: Boolean = false): String? {
        val clean = number.filter { it.isDigit() || it in "+*#," }
        if (clean.isEmpty()) return "empty number"
        val extras = Bundle()
        app.sims.accountFor(sub)?.let { extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
        if (dryRun) return null
        lastDial = Triple(clean, sub, SystemClock.elapsedRealtime())
        return try {
            ctx.getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel", clean, null), extras)
            null
        } catch (t: Throwable) {
            lastDial = null
            t.message ?: t.javaClass.simpleName
        }
    }

    // ------------------------------------------------------------------ Fallback call tracker (when InCallService is not bound)

    @SuppressLint("MissingPermission")
    fun startFallbackTracker(ctx: Context) {
        if (phoneStateReceiver != null) return
        val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        val r = object : BroadcastReceiver() {
            @Suppress("DEPRECATION")
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
                val num = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)?.takeIf { it.isNotBlank() }
                val stStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                val state = when (stStr) {
                    TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                    TelephonyManager.EXTRA_STATE_IDLE -> TelephonyManager.CALL_STATE_IDLE
                    else -> null
                }
                if (num != null) onFallbackIncomingNumber(num)
                if (state != null && subCallbacks.isEmpty()) {
                    onFallbackCallState(SubscriptionManager.INVALID_SUBSCRIPTION_ID, state, num)
                }
            }
        }
        phoneStateReceiver = r
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            else @Suppress("DEPRECATION") ctx.registerReceiver(r, filter)
        }
        registerFallbackSubs(ctx)
        runCatching {
            val sm = ctx.getSystemService(SubscriptionManager::class.java)
            val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
                override fun onSubscriptionsChanged() { registerFallbackSubs(ctx) }
            }
            subChangedListener = listener
            if (Build.VERSION.SDK_INT >= 30) sm.addOnSubscriptionsChangedListener({ main.post(it) }, listener)
            else @Suppress("DEPRECATION") sm.addOnSubscriptionsChangedListener(listener)
        }
    }

    fun stopFallbackTracker(ctx: Context) {
        phoneStateReceiver?.let { runCatching { ctx.unregisterReceiver(it) } }
        phoneStateReceiver = null
        subChangedListener?.let { l -> runCatching { ctx.getSystemService(SubscriptionManager::class.java).removeOnSubscriptionsChangedListener(l) } }
        subChangedListener = null
        for ((_, pair) in subCallbacks) {
            runCatching {
                if (Build.VERSION.SDK_INT >= 31) pair.first.unregisterTelephonyCallback(pair.second as android.telephony.TelephonyCallback)
                else @Suppress("DEPRECATION") pair.first.listen(pair.second as android.telephony.PhoneStateListener, android.telephony.PhoneStateListener.LISTEN_NONE)
            }
        }
        subCallbacks.clear()
        clearFallbackSilently()
    }

    @SuppressLint("MissingPermission")
    private fun registerFallbackSubs(ctx: Context) {
        if (ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
        val sm = ctx.getSystemService(SubscriptionManager::class.java) ?: return
        val tm = ctx.getSystemService(TelephonyManager::class.java) ?: return
        val subs = runCatching { sm.activeSubscriptionInfoList?.map { it.subscriptionId } ?: emptyList() }.getOrDefault(emptyList())
        for (gone in subCallbacks.keys - subs.toSet()) {
            subCallbacks.remove(gone)?.let { (t, cb) ->
                runCatching {
                    if (Build.VERSION.SDK_INT >= 31) t.unregisterTelephonyCallback(cb as android.telephony.TelephonyCallback)
                    else @Suppress("DEPRECATION") t.listen(cb as android.telephony.PhoneStateListener, android.telephony.PhoneStateListener.LISTEN_NONE)
                }
            }
        }
        for (sub in subs) {
            if (subCallbacks.containsKey(sub)) continue
            val t = tm.createForSubscriptionId(sub)
            runCatching {
                val cb: Any = if (Build.VERSION.SDK_INT >= 31) {
                    val c = object : android.telephony.TelephonyCallback(), android.telephony.TelephonyCallback.CallStateListener {
                        override fun onCallStateChanged(state: Int) { onFallbackCallState(sub, state, null) }
                    }
                    t.registerTelephonyCallback({ main.post(it) }, c)
                    c
                } else {
                    @Suppress("DEPRECATION")
                    val l = object : android.telephony.PhoneStateListener() {
                        @Deprecated("Deprecated in Java")
                        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                            onFallbackCallState(sub, state, phoneNumber?.takeIf { it.isNotBlank() })
                        }
                    }
                    @Suppress("DEPRECATION")
                    t.listen(l, android.telephony.PhoneStateListener.LISTEN_CALL_STATE)
                    l
                }
                subCallbacks[sub] = t to cb
            }
        }
    }

    internal fun onFallbackIncomingNumber(num: String) = main.post {
        lastIncoming = num to SystemClock.elapsedRealtime()
        if (anyService != null || table.values().isNotEmpty()) return@post
        val fb = fallback.values.firstOrNull { it.dir == "in" && it.state == "ringing" && it.num.isEmpty() } ?: return@post
        fb.num = num
        emitFallback(fb)
    }

    internal fun onFallbackCallState(sub: Int, state: Int, number: String?) = main.post {
        if (anyService != null || table.values().isNotEmpty()) {
            clearFallbackSilently()
            return@post
        }
        if (!number.isNullOrBlank()) lastIncoming = number to SystemClock.elapsedRealtime()
        val realSub = sub.takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                val existing = fallbackBySub[sub]?.takeIf { it.state == "ringing" }
                if (existing != null) {
                    if (existing.num.isEmpty() && !number.isNullOrBlank()) {
                        existing.num = number
                        emitFallback(existing)
                    }
                    return@post
                }
                val num = number?.takeIf { it.isNotBlank() }
                    ?: lastIncoming?.takeIf { SystemClock.elapsedRealtime() - it.second < 5_000 }?.first
                    ?: ""
                if (num.isNotEmpty() && runCatching { app.lists.isBlocked(num) }.getOrDefault(false)) return@post
                val cid = "fb-" + UUID.randomUUID().toString().substring(0, 6)
                val fb = FallbackCall(cid, num, null, "ringing", "in", realSub)
                fallback[cid] = fb
                fallbackBySub[sub] = fb
                emitFallback(fb)
                if (num.isEmpty()) {
                    main.postDelayed({
                        if (fallback.containsKey(cid) && fb.num.isEmpty()) {
                            lastIncoming?.takeIf { SystemClock.elapsedRealtime() - it.second < 5_000 }?.first?.let {
                                fb.num = it
                                emitFallback(fb)
                            }
                        }
                    }, 350)
                }
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                val existing = fallbackBySub[sub] ?: fallback.values.firstOrNull { it.state == "ringing" }
                if (existing != null && existing.state == "ringing") {
                    existing.state = "active"
                    existing.since = System.currentTimeMillis()
                    emitFallback(existing)
                } else if (existing == null) {
                    val dial = lastDial?.takeIf { SystemClock.elapsedRealtime() - it.third < 30_000 }
                    lastDial = null
                    val cid = "fb-" + UUID.randomUUID().toString().substring(0, 6)
                    val fb = FallbackCall(cid, dial?.first ?: "", null, "dialing", "out", dial?.second ?: realSub)
                    fallback[cid] = fb
                    fallbackBySub[sub] = fb
                    emitFallback(fb)
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                val gone = fallbackBySub.remove(sub)
                if (gone != null) {
                    fallback.remove(gone.cid)
                    endedIds.add(gone.cid)
                    gone.state = "ended"
                    emitFallback(gone)
                } else if (sub == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    for (fb in fallback.values.toList()) {
                        fallback.remove(fb.cid)
                        endedIds.add(fb.cid)
                        fb.state = "ended"
                        emitFallback(fb)
                    }
                    fallbackBySub.clear()
                }
            }
        }
    }

    private fun emitFallback(fb: FallbackCall) {
        val info = fb.toInfo()
        listeners.forEach { it(info) }
    }

    internal fun handlePhoneStateBroadcast(intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        @Suppress("DEPRECATION")
        val num = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)?.takeIf { it.isNotBlank() }
        val stStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
        val state = when (stStr) {
            TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
            TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
            TelephonyManager.EXTRA_STATE_IDLE -> TelephonyManager.CALL_STATE_IDLE
            else -> null
        }
        if (num != null) onFallbackIncomingNumber(num)
        if (state != null && subCallbacks.isEmpty()) {
            onFallbackCallState(SubscriptionManager.INVALID_SUBSCRIPTION_ID, state, num)
        }
    }
}

/** Wakes the bridge on incoming/outgoing SIM calls if the process was stopped, and feeds fallback call tracking. */
class CallStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        runCatching {
            val bt = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_ADVERTISE else Manifest.permission.BLUETOOTH
            if (app.tether.link.LinkService.running == null && context.checkSelfPermission(bt) == PackageManager.PERMISSION_GRANTED) {
                app.tether.link.LinkService.start(context.applicationContext)
            }
        }
        CallRegistry.handlePhoneStateBroadcast(intent)
    }
}

/** Companion in-call service: bound when MANAGE_ONGOING_CALLS / CALL_COMPANION_APP is active alongside the default dialer. */
class TetherCompanionInCallService : InCallService() {
    override fun onBind(intent: Intent?): android.os.IBinder? {
        CallRegistry.companionService = this
        Log.i(CallRegistry.TAG, "companion in-call service bound")
        return super.onBind(intent)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (CallRegistry.companionService === this) CallRegistry.companionService = null
        Log.i(CallRegistry.TAG, "companion in-call service unbound")
        return super.onUnbind(intent)
    }

    override fun onCallAdded(call: Call) {
        if (CallRegistry.service != null && CallRegistry.isTracked(call)) return
        val d = call.details
        if (d.hasProperty(Call.Details.PROPERTY_SELF_MANAGED) && d.accountHandle?.componentName?.packageName != packageName) return
        Log.i(CallRegistry.TAG, "companion call added state=${CallRegistry.stateName(call.stateCompat())} (${call.stateCompat()}) out=${call.isOutgoing()}")
        CallRegistry.added(call)
    }

    override fun onCallRemoved(call: Call) {
        if (CallRegistry.service != null && !CallRegistry.isTracked(call)) return
        CallRegistry.removed(call)
    }
}

/** Default-dialer in-call service: owns call control, the on-device call screen and the call notification. */
class TetherInCallService : InCallService() {
    override fun onCreate() {
        super.onCreate()
        CallRegistry.service = this
    }

    override fun onDestroy() {
        if (CallRegistry.service === this) CallRegistry.service = null
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        val d = call.details
        if (d.hasProperty(Call.Details.PROPERTY_SELF_MANAGED) && d.accountHandle?.componentName?.packageName != packageName) {
            return // another app's VoIP call; it has its own UI
        }
        // Last line of defence for blocked callers (screening normally stops them first): no ring, no forwarding.
        if (call.stateCompat() in setOf(Call.STATE_NEW, Call.STATE_RINGING) && !call.isOutgoing() &&
            runCatching { (application as TetherApp).lists.isBlocked(d.handle?.schemeSpecificPart ?: "") }.getOrDefault(false)) {
            Log.i(CallRegistry.TAG, "blocked caller: rejected without ringing")
            call.reject(false, null)
            return
        }
        Log.i(CallRegistry.TAG, "call added state=${CallRegistry.stateName(call.stateCompat())} (${call.stateCompat()}) out=${call.isOutgoing()} handle=${d.handle != null}")
        CallRegistry.added(call)
        call.registerCallback(uiCallback)
        showCallUi()
        // A call dialed on this phone itself (Tether's dial pad, Samsung's, a tel: link) opens the call screen at once,
        // as any phone app does: the notification's full-screen intent does that only while the phone is locked. Not
        // for a client's dial (the client has the call), an MMI code (telephony shows its answer) or the test line.
        val info = CallRegistry.info(call)
        if (call.isOutgoing() && !CallScreen.isMmi(info.num) && !CallRegistry.isTestCall(this, info.cid) &&
            runCatching { (application as TetherApp).hub.callOnPhone() }.getOrDefault(true)) openCallScreen(false)
    }

    private val uiCallback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            // Not for a call already removed: a late callback re-posted its ongoing-call notification (see CallTable).
            if (state == Call.STATE_DISCONNECTED || !CallRegistry.isTracked(call)) return
            showCallUi()
        }
    }

    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(uiCallback)
        CallRegistry.removed(call)
        // The notification follows the call that is left: a declined waiting call left its Answer / Decline behind.
        showCallUi()
    }

    /** Telecom's "show the call screen" (another app's in-call button, TelecomManager.showInCallScreen). */
    override fun onBringToForeground(showDialpad: Boolean) = openCallScreen(showDialpad)

    private fun openCallScreen(keypad: Boolean) {
        runCatching {
            startActivity(Intent(this, CallActivity::class.java).putExtra("keypad", keypad).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.w(CallRegistry.TAG, "call screen not opened: ${it.javaClass.simpleName}") }
    }

    /**
     * The call notification, for the call the screen shows ([CallScreen.main]: the ringing one, else the active one);
     * none once no call is left. An MMI code's short call gets none (telephony shows the code's answer).
     */
    private fun showCallUi() {
        val nm = getSystemService(NotificationManager::class.java)
        val info = CallScreen.main(CallRegistry.list()) ?: run { nm.cancel(NOTIF_CALL); return }
        val open = PendingIntent.getActivity(this, 1, Intent(this, CallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        // The pop-up: the same screen, marked as opened by itself so it closes again once the call is bridged and the
        // owner chose not to see it. The ongoing call notification (with its buttons) stays either way.
        val popup = PendingIntent.getActivity(this, 5, Intent(this, CallActivity::class.java).putExtra("auto", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        val showScreen = runCatching { (application as TetherApp).hub.showsCallScreen() }.getOrDefault(true)
        val callStyle = CallNotice.usesCallStyle(Build.VERSION.SDK_INT, fullScreen = showScreen)
        try {
            nm.notify(NOTIF_CALL, callNotification(info, open, popup.takeIf { showScreen }, callStyle))
        } catch (e: RuntimeException) {
            // Never let the notification end the app: its Bluetooth link and the call's audio go with it (issue #43).
            Log.w(CallRegistry.TAG, "call notification refused: ${e.message}")
            if (callStyle) runCatching { nm.notify(NOTIF_CALL, callNotification(info, open, popup.takeIf { showScreen }, false)) }
        }
    }

    private fun callNotification(info: CallInfo, open: PendingIntent, popup: PendingIntent?, callStyle: Boolean): Notification {
        val who = info.name ?: info.num.ifEmpty { getString(R.string.unknown_caller) }
        val b = Notification.Builder(this, TetherApp.CH_CALLS)
            .setSmallIcon(R.drawable.ic_tether)
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
        if (popup != null) b.setFullScreenIntent(popup, true)
        if (callStyle && Build.VERSION.SDK_INT >= 31) {
            val person = Person.Builder().setName(who).setImportant(true).build()
            b.setStyle(if (info.state == "ringing") {
                Notification.CallStyle.forIncomingCall(person, action("decline", info.cid, 2), answerAction(info.cid))
            } else {
                Notification.CallStyle.forOngoingCall(person, action("end", info.cid, 4))
            })
        } else {
            // Android 8-11 have no CallStyle, and Android 12+ allows it only with the full-screen intent (CallNotice):
            // a plain call notification with the same buttons.
            b.setContentTitle(who).setContentText(getString(if (info.state == "ringing") R.string.call_incoming else R.string.call_ongoing))
            val acts = if (info.state == "ringing") listOf("decline", "answer") else listOf("end")
            for (a in acts) {
                val label = getString(when (a) { "decline" -> R.string.call_decline; "answer" -> R.string.call_answer; else -> R.string.call_end })
                val pi = if (a == "answer") answerAction(info.cid) else action(a, info.cid, if (a == "decline") 2 else 4)
                b.addAction(Notification.Action.Builder(null, label, pi).build())
            }
        }
        return b.build()
    }

    /** Answer opens the call screen (over the lock screen too: showWhenLocked), as every phone app does. */
    private fun answerAction(cid: String) = PendingIntent.getActivity(this, 3,
        Intent(this, CallActivity::class.java).putExtra("action", "answer").putExtra("cid", cid)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Decline and End act without opening a screen (the phone may be locked, or in a bag). */
    private fun action(a: String, cid: String, code: Int) = PendingIntent.getBroadcast(this, code,
        Intent(this, CallActionReceiver::class.java).putExtra("action", a).putExtra("cid", cid),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    companion object { const val NOTIF_CALL = 20 }
}

/** The call notification's Decline and End buttons. */
class CallActionReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val cid = intent.getStringExtra("cid") ?: return
        when (intent.getStringExtra("action")) {
            "decline" -> CallRegistry.reject(cid)
            "end" -> CallRegistry.end(cid)
        }
    }
}

/** Whether the call is outgoing: `Call.Details.getCallDirection` from Android 10; before, the state it was first seen in. */
fun Call.isOutgoing(): Boolean =
    if (Build.VERSION.SDK_INT >= 29) details.callDirection == Call.Details.DIRECTION_OUTGOING else CallRegistry.firstSeenOutgoing(this)

/** The call's state: `Call.Details.getState` only exists from Android 12, `Call.getState` is deprecated there. */
fun Call.stateCompat(): Int =
    if (Build.VERSION.SDK_INT >= 31) details.state else @Suppress("DEPRECATION") state
