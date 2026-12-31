package app.tether.ui

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.CallLog
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.text.format.DateUtils
import android.view.HapticFeedbackConstants
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tether.R
import app.tether.TetherApp
import app.tether.core.CallEntry
import app.tether.core.Contact
import app.tether.core.ContactSearch
import app.tether.core.KeypadMatch
import app.tether.data.Ussd
import app.tether.data.UssdCode
import app.tether.telecom.CallRegistry
import app.tether.telecom.CallScreen
import app.tether.ui.compose.SimLinkTheme
import org.json.JSONObject

/**
 * Built-in phone dialer and recent calls in Jetpack Compose: filter chips, searchable history,
 * contact directory, T9 matching, dual-SIM call buttons, USSD, and secret dialer codes.
 */
class DialerActivity : ComponentActivity() {
    private lateinit var app: TetherApp
    private var contacts by mutableStateOf<List<Contact>>(emptyList())
    private var index = KeypadMatch.Index(emptyList())
    private var recentRows by mutableStateOf<List<CallEntry>>(emptyList())
    private var recentNames by mutableStateOf<List<String?>>(emptyList())
    private var generation = 0

    private var number by mutableStateOf("")
    private var padVisible by mutableStateOf(false)
    private var searching by mutableStateOf(false)
    private var filter by mutableIntStateOf(0)
    private var searchTerm by mutableStateOf("")

    private val simNames by lazy {
        runCatching { app.sims.sims() }.getOrDefault(emptyList()).takeIf { it.size > 1 }
            ?.associate { it.optInt("sub") to it.optString("name") } ?: emptyMap()
    }

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(Language.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as TetherApp
        padVisible = savedInstanceState?.getBoolean("pad") ?: (intent.action == Intent.ACTION_DIAL)
        savedInstanceState?.getString("digits")?.let { number = it }
        if (savedInstanceState == null) fill(intent)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        searching -> closeSearch()
                        padVisible -> padVisible = false
                        else -> {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        }
                    }
                }
            },
        )

        setContent {
            SimLinkTheme {
                DialerScreen()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("digits", number)
        outState.putBoolean("pad", padVisible)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        padVisible = intent.action == Intent.ACTION_DIAL
        fill(intent)
    }

    private fun fill(i: Intent?) {
        val n = i?.data?.takeIf { it.scheme == "tel" }?.schemeSpecificPart ?: return
        padVisible = true
        number = n
    }

    @SuppressLint("MissingPermission")
    override fun onResume() {
        super.onResume()
        loadRecents()
        runCatching { getSystemService(TelecomManager::class.java).cancelMissedCallsNotification() }
    }

    private fun closeSearch() {
        searching = false
        searchTerm = ""
    }

    private fun loadRecents() {
        val load = ++generation
        Thread {
            val list = runCatching { app.callLog.since(0, 120).sortedByDescending { it.date } }.getOrDefault(emptyList())
            val resolved = mutableMapOf<String, String?>()
            val names = list.map { entry ->
                entry.name ?: entry.num.takeIf { it.isNotBlank() }?.let { n ->
                    if (n !in resolved) resolved[n] = runCatching { app.contacts.nameFor(n) }.getOrNull()
                    resolved[n]
                }
            }
            val people = runCatching { app.contacts.all(withPhotos = false) }.getOrDefault(emptyList()).sortedBy { ContactSearch.fold(it.name) }
            val prepared = KeypadMatch.Index(people)
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != load) return@runOnUiThread
                contacts = people
                index = prepared
                recentRows = list
                recentNames = names
            }
        }.start()
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun DialerScreen() {
        val view = LocalView.current
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
            color = colorResource(R.color.background),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (!padVisible) {
                    // Header
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (searching) {
                            IconButton(
                                onClick = { closeSearch() },
                                modifier = Modifier.semantics { contentDescription = getString(android.R.string.cancel) },
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = getString(android.R.string.cancel), tint = colorResource(R.color.text))
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(22.dp))
                                    .background(colorResource(R.color.surface))
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                            ) {
                                if (searchTerm.isEmpty()) {
                                    Text(getString(R.string.dialer_search_calls), style = MaterialTheme.typography.bodyMedium, color = colorResource(R.color.muted))
                                }
                                BasicTextField(
                                    value = searchTerm,
                                    onValueChange = { searchTerm = it.trim() },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colorResource(R.color.text)),
                                    cursorBrush = SolidColor(colorResource(R.color.accent)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .semantics { editableText = AnnotatedString(searchTerm) },
                                )
                            }
                            IconButton(onClick = { searchTerm = "" }) {
                                Icon(Icons.Rounded.Close, contentDescription = getString(R.string.dial_delete), tint = colorResource(R.color.muted))
                            }
                        } else {
                            Text(
                                text = getString(R.string.dialer_recents),
                                style = MaterialTheme.typography.headlineMedium,
                                color = colorResource(R.color.text),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 6.dp),
                            )
                            IconButton(onClick = { searching = true }) {
                                Icon(Icons.Rounded.Search, contentDescription = getString(R.string.dialer_search_calls), tint = colorResource(R.color.accent))
                            }
                            IconButton(onClick = { directory(true) }) {
                                Icon(Icons.Rounded.Star, contentDescription = getString(R.string.dialer_favorites), tint = colorResource(R.color.accent))
                            }
                            IconButton(onClick = { directory(false) }) {
                                Icon(Icons.Rounded.Person, contentDescription = getString(R.string.dialer_contacts), tint = colorResource(R.color.accent))
                            }
                        }
                    }

                    // Filter Chips
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 14.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            0 to R.string.dialer_all,
                            3 to R.string.dialer_missed,
                            1 to R.string.call_type_in,
                            2 to R.string.call_type_out,
                            6 to R.string.call_type_blocked,
                        ).forEach { (type, title) ->
                            val active = type == filter
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(colorResource(if (active) R.color.accent else R.color.surface))
                                    .border(1.dp, colorResource(if (active) R.color.accent else R.color.surface_border), RoundedCornerShape(20.dp))
                                    .clickable { filter = type }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = getString(title),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal),
                                    color = colorResource(if (active) R.color.background else R.color.text),
                                )
                            }
                        }
                    }

                    // Recents List + FAB
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        RecentsList()
                        FloatingActionButton(
                            onClick = { padVisible = true; searching = false },
                            containerColor = colorResource(R.color.accent),
                            contentColor = colorResource(R.color.background),
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(20.dp)
                                .size(64.dp),
                        ) {
                            Icon(Icons.Rounded.Dialpad, contentDescription = getString(R.string.call_keypad), modifier = Modifier.size(26.dp))
                        }
                    }
                } else {
                    // Pad Open: T9 Suggestions Top + Keypad Bottom
                    Column(modifier = Modifier.fillMaxSize()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = { padVisible = false }) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = getString(R.string.call_keypad_hide), tint = colorResource(R.color.accent))
                            }
                            Text(
                                text = getString(R.string.call_keypad),
                                style = MaterialTheme.typography.titleLarge,
                                color = colorResource(R.color.text),
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { directory(false) }) {
                                Icon(Icons.Rounded.Person, contentDescription = getString(R.string.dialer_contacts), tint = colorResource(R.color.accent))
                            }
                        }

                        // T9 Matches
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp),
                        ) {
                            T9Matches()
                        }

                        // Dialpad Sheet
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                            color = colorResource(R.color.surface),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { padVisible = false }
                                        .padding(vertical = 6.dp)
                                        .semantics { contentDescription = getString(R.string.call_keypad_hide) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .width(40.dp)
                                            .height(4.dp)
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(colorResource(R.color.muted).copy(alpha = 0.5f)),
                                    )
                                }

                                // Number Display Row
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val canAdd = number.isNotBlank() && number.none { it == '*' || it == '#' }
                                    IconButton(onClick = { if (canAdd) addNumber(number) }, enabled = canAdd) {
                                        if (canAdd) Icon(Icons.Rounded.PersonAdd, contentDescription = getString(R.string.dialer_add), tint = colorResource(R.color.accent))
                                    }
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Text(
                                            text = number.ifEmpty { getString(R.string.dialer_hint) },
                                            style = MaterialTheme.typography.headlineMedium.copy(
                                                fontSize = when {
                                                    number.length > 16 -> 18.sp
                                                    number.length > 11 -> 23.sp
                                                    else -> 30.sp
                                                },
                                            ),
                                            color = colorResource(if (number.isEmpty()) R.color.muted else R.color.text),
                                            textAlign = TextAlign.Center,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier
                                                .weight(1f)
                                                .semantics { editableText = AnnotatedString(number) },
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clip(CircleShape)
                                            .then(
                                                if (number.isNotEmpty()) {
                                                    Modifier.combinedClickable(
                                                        onClick = { if (number.isNotEmpty()) number = number.dropLast(1) },
                                                        onLongClick = { number = "" },
                                                    )
                                                } else Modifier,
                                            )
                                            .semantics { contentDescription = getString(R.string.dial_delete) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (number.isNotEmpty()) {
                                            Icon(Icons.AutoMirrored.Rounded.Backspace, contentDescription = getString(R.string.dial_delete), tint = colorResource(R.color.accent))
                                        }
                                    }
                                }

                                Spacer(Modifier.height(6.dp))
                                val letters = listOf("", "", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ")
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf("123", "456", "789", "*0#").forEach { line ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                line.forEach { d ->
                                                    val sub = if (d == '0') "+" else letters.getOrNull(d - '0').orEmpty()
                                                    Column(
                                                        modifier = Modifier
                                                            .weight(1f)
                                                            .height(58.dp)
                                                            .clip(RoundedCornerShape(28.dp))
                                                            .background(colorResource(R.color.background))
                                                            .border(1.dp, colorResource(R.color.surface_border), RoundedCornerShape(28.dp))
                                                            .combinedClickable(
                                                                onClick = {
                                                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                                                    number += d
                                                                },
                                                                onLongClick = {
                                                                    when (d) {
                                                                        '0' -> number += "+"
                                                                        '1' -> voicemail()
                                                                    }
                                                                },
                                                            ),
                                                        horizontalAlignment = Alignment.CenterHorizontally,
                                                        verticalArrangement = Arrangement.Center,
                                                    ) {
                                                        Text(
                                                            text = d.toString(),
                                                            style = MaterialTheme.typography.titleLarge.copy(fontSize = 24.sp),
                                                            color = colorResource(R.color.text),
                                                            textAlign = TextAlign.Center,
                                                        )
                                                        if (sub.isNotEmpty()) {
                                                            Text(
                                                                text = sub,
                                                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp, letterSpacing = 1.sp),
                                                                color = colorResource(R.color.muted),
                                                                textAlign = TextAlign.Center,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                Spacer(Modifier.height(10.dp))
                                val sims = runCatching { app.sims.sims() }.getOrDefault(emptyList())
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    if (sims.size > 1) {
                                        sims.forEach { s ->
                                            CallActionButton(
                                                label = getString(R.string.dial_on_sim, s.optString("name")),
                                                modifier = Modifier.weight(1f),
                                            ) { place(s.optInt("sub")) }
                                        }
                                    } else {
                                        CallActionButton(
                                            label = getString(R.string.dial),
                                            modifier = Modifier.weight(1f),
                                        ) { place(sims.firstOrNull()?.optInt("sub")) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun CallActionButton(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
        Button(
            onClick = onClick,
            modifier = modifier.height(54.dp),
            shape = RoundedCornerShape(27.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = colorResource(R.color.accent),
                contentColor = colorResource(R.color.background),
            ),
        ) {
            Icon(Icons.Rounded.Call, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    private fun T9Matches() {
        val query = number
        if (query.any { it == '*' || it == '#' }) return
        val choices = if (query.isEmpty()) {
            contacts.filter { it.starred }.flatMap { person -> person.phones.take(1).map { person.name to it.n } }
                .ifEmpty {
                    recentRows.mapIndexedNotNull { i, call ->
                        recentNames.getOrNull(i)?.let { it to call.num }
                    }.distinctBy { it.second }
                }.take(8)
        } else {
            index.suggestions(query).take(16).map { it.name to it.number }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (choices.isEmpty() && query.isNotEmpty()) {
                TextButton(onClick = { addNumber(query) }) {
                    Icon(Icons.Rounded.PersonAdd, contentDescription = null, tint = colorResource(R.color.accent))
                    Spacer(Modifier.width(8.dp))
                    Text(getString(R.string.dialer_add), color = colorResource(R.color.accent))
                }
            }
            choices.forEach { (name, value) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(colorResource(R.color.surface))
                        .border(1.dp, colorResource(R.color.surface_border), RoundedCornerShape(18.dp))
                        .clickable {
                            number = value
                            padVisible = true
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(colorResource(R.color.background)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(name.take(1).uppercase(), style = MaterialTheme.typography.titleMedium, color = colorResource(R.color.accent))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.bodyLarge, color = colorResource(R.color.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Text(value, style = MaterialTheme.typography.bodySmall, color = colorResource(R.color.muted))
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun RecentsList() {
        val list = recentRows
        val names = recentNames
        val visible = list.indices.filter {
            (filter == 0 || list[it].type == filter) &&
                (searchTerm.isBlank() || ContactSearch.matches(searchTerm, listOfNotNull(names.getOrNull(it)), listOf(list[it].num)))
        }
        if (visible.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = getString(if (searchTerm.isBlank() && filter == 0) R.string.dialer_recents_empty else R.string.dialer_no_calls),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colorResource(R.color.muted),
                )
            }
            return
        }

        val groups = mutableListOf<MutableList<Int>>()
        for (i in visible) {
            val previous = groups.lastOrNull()?.firstOrNull()?.let(list::get)
            val e = list[i]
            if (previous == null || e.num.isBlank() || previous.num != e.num || previous.type != e.type ||
                previous.sub != e.sub || kotlin.math.abs(previous.date - e.date) !in 0L..3600000L ||
                DateUtils.formatDateTime(this, previous.date, DateUtils.FORMAT_SHOW_DATE) != DateUtils.formatDateTime(this, e.date, DateUtils.FORMAT_SHOW_DATE)
            ) {
                groups.add(mutableListOf())
            }
            groups.last().add(i)
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 92.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            var lastDay = ""
            groups.forEach { group ->
                val i = group.first()
                val e = list[i]
                val day = if (DateUtils.isToday(e.date)) getString(R.string.dialer_today)
                else DateUtils.formatDateTime(this@DialerActivity, e.date, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY)
                if (day != lastDay) {
                    lastDay = day
                    Text(
                        text = day,
                        style = MaterialTheme.typography.labelMedium,
                        color = colorResource(R.color.muted),
                        modifier = Modifier.padding(start = 6.dp, top = 10.dp, bottom = 4.dp),
                    )
                }
                val missed = e.type == CallLog.Calls.MISSED_TYPE
                val name = names.getOrNull(i)
                val who = name ?: e.num.ifEmpty { getString(R.string.unknown_caller) }
                val kind = getString(
                    when (e.type) {
                        CallLog.Calls.MISSED_TYPE -> R.string.call_type_missed
                        CallLog.Calls.OUTGOING_TYPE -> R.string.call_type_out
                        CallLog.Calls.REJECTED_TYPE -> R.string.call_type_rejected
                        CallLog.Calls.BLOCKED_TYPE -> R.string.call_type_blocked
                        else -> R.string.call_type_in
                    },
                )
                val sim = simName(e.sub)
                val subLine = listOfNotNull(kind, group.size.takeIf { it > 1 }?.let { "×$it" }, sim).joinToString(" · ")

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(colorResource(R.color.surface))
                        .border(1.dp, colorResource(R.color.surface_border), RoundedCornerShape(18.dp))
                        .combinedClickable(
                            onClick = {
                                if (e.num.isNotBlank()) {
                                    number = e.num
                                    padVisible = true
                                }
                            },
                            onLongClick = { details(e, who, list.filter { it.num == e.num }) },
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(colorResource(R.color.background)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (!name.isNullOrEmpty()) {
                            Text(name.take(1).uppercase(), style = MaterialTheme.typography.titleMedium, color = colorResource(R.color.accent))
                        } else {
                            Icon(
                                Icons.Rounded.Call,
                                contentDescription = null,
                                tint = colorResource(if (missed) R.color.bad else R.color.muted),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = who,
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = colorResource(if (missed) R.color.bad else R.color.text),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = subLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = colorResource(R.color.muted),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = DateUtils.formatDateTime(this@DialerActivity, e.date, DateUtils.FORMAT_SHOW_TIME),
                        style = MaterialTheme.typography.bodySmall,
                        color = colorResource(R.color.muted),
                    )
                    IconButton(onClick = { details(e, who, list.filter { it.num == e.num }) }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = getString(R.string.dialer_details), tint = colorResource(R.color.muted))
                    }
                }
            }
        }
    }

    private fun place(sub: Int?) {
        val n = number.trim()
        if (n.isEmpty()) return
        CallScreen.secretCode(n)?.let { code ->
            runCatching { getSystemService(TelephonyManager::class.java).sendDialerSpecialCode(code) }
                .onFailure { Toast.makeText(this, getString(R.string.dial_failed, it.javaClass.simpleName), Toast.LENGTH_LONG).show() }
            number = ""
            return
        }
        if (UssdCode.valid(n)) {
            ussd(n, sub)
            return
        }
        val err = CallRegistry.dial(this, n, sub)
        if (err != null) Toast.makeText(this, getString(R.string.dial_failed, err), Toast.LENGTH_LONG).show()
        else number = ""
    }

    private fun ussd(code: String, sub: Int?) {
        val dialog = AlertDialog.Builder(this).setTitle(code).setMessage(R.string.ussd_waiting)
            .setPositiveButton(android.R.string.ok, null).show()
        Thread {
            val r: JSONObject = Ussd(this).send(code, sub)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                dialog.setMessage(if (r.optBoolean("ok")) r.optString("text") else getString(R.string.ussd_failed) + "\n" + r.optString("err"))
            }
        }.start()
        number = ""
    }

    @SuppressLint("MissingPermission")
    private fun voicemail() {
        val extras = Bundle()
        app.sims.accountFor(null)?.let { extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
        runCatching { getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("voicemail", "", null), extras) }
            .onFailure { Toast.makeText(this, getString(R.string.dial_failed, it.message ?: it.javaClass.simpleName), Toast.LENGTH_LONG).show() }
    }

    private fun addNumber(value: String) {
        val insert = Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI)
            .putExtra(ContactsContract.Intents.Insert.PHONE, value)
        runCatching { startActivity(insert) }.onFailure { Toast.makeText(this, it.javaClass.simpleName, Toast.LENGTH_SHORT).show() }
    }

    private fun directory(favorites: Boolean) {
        val people = contacts.filter { !favorites || it.starred }.flatMap { c ->
            c.phones.filter { it.n.isNotBlank() }.map { c.name to it.n }
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        val search = EditText(this).apply { setHint(R.string.dialer_search); setSingleLine() }
        var shown = people
        fun filter() {
            shown = people.filter { ContactSearch.matches(search.text.toString(), listOf(it.first), listOf(it.second)) }
            adapter.clear()
            adapter.addAll(shown.map { it.first + "  ·  " + it.second })
            search.setHint(if (shown.isEmpty()) R.string.dialer_empty else R.string.dialer_search)
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = filter()
        })
        filter()
        AlertDialog.Builder(this).setTitle(if (favorites) R.string.dialer_favorites else R.string.dialer_contacts)
            .setCustomTitle(search).setAdapter(adapter) { _, i -> number = shown[i].second; padVisible = true }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun details(e: CallEntry, who: String, records: List<CallEntry>) {
        val d = resources.displayMetrics.density
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((22 * d).toInt(), (12 * d).toInt(), (22 * d).toInt(), (16 * d).toInt()) }
        val dialog = AlertDialog.Builder(this).setTitle(who).setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton(android.R.string.cancel, null).create()
        if (e.num.isNotBlank()) {
            if (who != e.num) box.addView(TextView(this).apply { text = e.num; setTextColor(getColor(R.color.muted)); textSize = 16f })
            fun option(title: Int, block: () -> Unit) {
                box.addView(TextView(this).apply {
                    text = getString(title); setTextColor(getColor(R.color.accent)); textSize = 16f
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setOnClickListener { dialog.dismiss(); block() }
                }, LinearLayout.LayoutParams(-1, (48 * d).toInt()))
            }
            option(R.string.call_keypad) { number = e.num; padVisible = true }
            option(R.string.dialer_message) {
                runCatching { startActivity(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", e.num, null))) }
                    .onFailure { Toast.makeText(this, it.javaClass.simpleName, Toast.LENGTH_SHORT).show() }
            }
            option(R.string.action_copy) {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", e.num))
            }
            if (who == e.num) option(R.string.dialer_add) { addNumber(e.num) }
        }
        for (call in if (e.num.isBlank()) listOf(e) else records) {
            val stamp = DateUtils.formatDateTime(this, call.date, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE)
            val direction = getString(
                when (call.type) {
                    2 -> R.string.call_type_out
                    3 -> R.string.call_type_missed
                    5 -> R.string.call_type_rejected
                    6 -> R.string.call_type_blocked
                    else -> R.string.call_type_in
                },
            )
            box.addView(TextView(this).apply {
                text = listOfNotNull(direction, simName(call.sub), stamp, if (call.dur > 0) DateUtils.formatElapsedTime(call.dur.toLong()) else null).joinToString(" · ")
                setTextColor(getColor(R.color.text)); textSize = 14f
                setPadding(0, (10 * d).toInt(), 0, (10 * d).toInt())
            })
        }
        dialog.show()
    }

    private fun simName(sub: Int?): String? = sub?.let { simNames[it] }
}
