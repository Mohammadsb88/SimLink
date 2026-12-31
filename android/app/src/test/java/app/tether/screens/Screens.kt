package app.tether.screens

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

/**
 * Helpers for screen tests across both classic Views (client app, AlertDialogs) and Jetpack Compose (app module).
 */
object Screens {
    fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
        shadowOf(Looper.getMainLooper()).idle()
    }

    fun later(ms: Long) {
        val steps = maxOf(1, (ms / 32).toInt())
        repeat(steps) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    fun settle(ms: Long = 2000, until: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (true) {
            idle()
            if (until()) return
            if (System.currentTimeMillis() > end) return
            Thread.sleep(10)
        }
    }

    fun all(v: View): List<View> = if (v is ViewGroup) listOf(v) + (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else listOf(v)

    fun root(a: Activity): View = a.window.decorView

    fun plain(t: CharSequence?): String = t?.toString()?.filterNot { it in "\u2066\u2067\u2068\u2069\u200e\u200f\u202a\u202b\u202c\u202d\u202e" } ?: ""

    private fun composeNodes(v: View): List<SemanticsNode> {
        val out = ArrayList<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            out += node
            node.children.forEach(::walk)
        }
        all(v).filterIsInstance<AbstractComposeView>().forEach { cv ->
            runCatching {
                val root = cv.getChildAt(0) ?: return@forEach
                val cls = root.javaClass
                val m = cls.methods.firstOrNull { it.name == "getSemanticsOwner" && it.parameterCount == 0 }
                    ?: cls.getDeclaredMethod("getSemanticsOwner").apply { isAccessible = true }
                val owner = m.invoke(root) as androidx.compose.ui.semantics.SemanticsOwner
                walk(owner.unmergedRootSemanticsNode)
            }
        }
        return out
    }

    private fun nodeTexts(node: SemanticsNode): List<String> {
        val out = ArrayList<String>()
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { s ->
            val p = plain(s.text)
            if (p.isNotEmpty()) out += p
        }
        node.config.getOrNull(SemanticsProperties.EditableText)?.let { s ->
            val p = plain(s.text)
            if (p.isNotEmpty()) out += p
        }
        return out
    }

    private fun nodeDescs(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.map(::plain)?.filter { it.isNotEmpty() }.orEmpty()

    /** Every text on the screen, in order (classic Views + Compose semantics). */
    fun texts(v: View): List<String> {
        val viewTexts = all(v).filterIsInstance<TextView>().filter { it.isShown }
            .map { plain(it.text) }.filter { it.isNotEmpty() }
        val cTexts = composeNodes(v).flatMap(::nodeTexts)
        return (viewTexts + cTexts).distinct()
    }

    fun texts(a: Activity) = texts(root(a))

    /** Clicks or checks a node in either Views or Compose. */
    sealed interface Target {
        class ViewTarget(val view: View) : Target
        class ComposeTarget(val node: SemanticsNode) : Target
    }

    fun find(v: View, text: String): TextView? {
        val shown = all(v).filterIsInstance<TextView>().filter { it.isShown }
        return shown.firstOrNull { plain(it.text) == text } ?: shown.singleOrNull { plain(it.text).contains(text) }
    }

    fun find(a: Activity, text: String) = find(root(a), text)

    fun has(a: Activity, text: String): Boolean =
        find(a, text) != null || findCompose(root(a), text) != null

    fun hasImage(a: Activity, contentDesc: String): Boolean {
        val hasViewImg = all(root(a)).filterIsInstance<android.widget.ImageView>().any { it.isShown && it.drawable != null }
        val hasComposeImg = composeNodes(root(a)).any { n -> nodeDescs(n).any { it == contentDesc || it.contains(contentDesc) } }
        return hasViewImg || hasComposeImg
    }

    private fun findCompose(v: View, text: String): SemanticsNode? {
        val nodes = composeNodes(v)
        return nodes.firstOrNull { n -> nodeTexts(n).any { it == text } || nodeDescs(n).any { it == text } }
            ?: nodes.firstOrNull { n -> nodeTexts(n).any { it.contains(text) } || nodeDescs(n).any { it.contains(text) } }
    }

    private fun findComposeDesc(v: View, desc: String): SemanticsNode? {
        val nodes = composeNodes(v)
        return nodes.firstOrNull { n -> nodeDescs(n).any { it == desc } }
            ?: nodes.firstOrNull { n -> nodeDescs(n).any { it.startsWith(desc) } }
    }

    fun findTarget(a: Activity, text: String): Target? {
        find(a, text)?.let { return Target.ViewTarget(it) }
        findCompose(root(a), text)?.let { return Target.ComposeTarget(it) }
        return null
    }

    fun require(a: Activity, text: String): TextView =
        find(a, text) ?: run { fail("\"$text\" not on screen; it shows: ${texts(a)}"); throw AssertionError() }

    fun byDesc(v: View, desc: String): View? {
        val shown = all(v).filter { it.isShown && it.contentDescription != null }
        return shown.firstOrNull { plain(it.contentDescription) == desc } ?: shown.firstOrNull { plain(it.contentDescription).startsWith(desc) }
    }

    fun byDesc(a: Activity, desc: String): Target {
        byDesc(root(a), desc)?.let { return Target.ViewTarget(it) }
        findComposeDesc(root(a), desc)?.let { return Target.ComposeTarget(it) }
        val descs = all(root(a)).filter { it.isShown }.mapNotNull { it.contentDescription?.let(::plain) } +
            composeNodes(root(a)).flatMap(::nodeDescs)
        fail("nothing described as \"$desc\"; there are: $descs")
        throw AssertionError()
    }

    fun isToggleChecked(a: Activity, desc: String): Boolean {
        return when (val t = byDesc(a, desc)) {
            is Target.ViewTarget -> (t.view as? android.widget.Checkable)?.isChecked == true
            is Target.ComposeTarget -> {
                var n: SemanticsNode? = t.node
                while (n != null) {
                    val state = n.config.getOrNull(SemanticsProperties.ToggleableState)
                    if (state != null) return state == androidx.compose.ui.state.ToggleableState.On
                    val sel = n.config.getOrNull(SemanticsProperties.Selected)
                    if (sel != null) return sel
                    n = n.parent
                }
                false
            }
        }
    }

    fun isRowRadioSelected(a: Activity, label: String): Boolean {
        val n = findCompose(root(a), label) ?: return false
        var cur: SemanticsNode? = n
        while (cur != null) {
            cur.config.getOrNull(SemanticsProperties.Selected)?.let { return it }
            for (ch in cur.children) {
                ch.config.getOrNull(SemanticsProperties.Selected)?.let { return it }
            }
            cur = cur.parent
        }
        return false
    }

    fun composeAction(node: SemanticsNode, long: Boolean = false) {
        var cur: SemanticsNode? = node
        val key = if (long) SemanticsActions.OnLongClick else SemanticsActions.OnClick
        while (cur != null) {
            val act = cur.config.getOrNull(key)
            if (act != null) {
                act.action?.invoke()
                later(TAP_SETTLE_MS)
                return
            }
            // Check direct children if semantics were placed on an unmerged container
            for (ch in cur.children) {
                val chAct = ch.config.getOrNull(key)
                if (chAct != null) {
                    chAct.action?.invoke()
                    later(TAP_SETTLE_MS)
                    return
                }
            }
            cur = cur.parent
        }
        fail("nothing ${if (long) "long-" else ""}clickable at compose node ${nodeTexts(node)} / ${nodeDescs(node)}")
    }

    fun list(a: Activity): android.widget.ListView = all(root(a)).filterIsInstance<android.widget.ListView>().firstOrNull { it.isShown }
        ?: run { fail("no list on screen: ${texts(a)}"); throw AssertionError() }

    fun rows(l: android.widget.ListView): List<View> = (0 until l.adapter.count).map { l.adapter.getView(it, null, l) }

    fun rowTexts(l: android.widget.ListView): List<List<String>> = rows(l).map { r ->
        all(r).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }.map { plain(it.text) }.filter { it.isNotEmpty() }
    }

    fun rowWith(l: android.widget.ListView, text: String): Int = rowTexts(l).indexOfFirst { r -> r.any { it == text || it.contains(text) } }
        .also { if (it < 0) fail("no row with \"$text\": ${rowTexts(l)}") }

    fun tapRow(l: android.widget.ListView, pos: Int) {
        l.performItemClick(l.adapter.getView(pos, null, l), pos, l.adapter.getItemId(pos)); idle()
    }

    fun longTapRow(l: android.widget.ListView, pos: Int) {
        val listener = l.onItemLongClickListener ?: run { fail("the list has no long press"); return }
        listener.onItemLongClick(l, l.adapter.getView(pos, null, l), pos, l.adapter.getItemId(pos)); idle()
    }

    fun tap(a: Activity, text: String) {
        val t = findTarget(a, text) ?: run { fail("\"$text\" not on screen; it shows: ${texts(a)}"); throw AssertionError() }
        when (t) {
            is Target.ViewTarget -> tap(t.view)
            is Target.ComposeTarget -> composeAction(t.node, long = false)
        }
    }

    fun tap(t: Target) {
        when (t) {
            is Target.ViewTarget -> tap(t.view)
            is Target.ComposeTarget -> composeAction(t.node, long = false)
        }
    }

    fun tap(v: View) {
        var t: View? = v
        while (t != null && !t.isClickable) t = t.parent as? View
        assertNotNull("nothing clickable at $v", t)
        t!!.performClick()
        later(TAP_SETTLE_MS)
    }

    private const val TAP_SETTLE_MS = 250L

    fun longTap(a: Activity, text: String) {
        val t = findTarget(a, text) ?: run { fail("\"$text\" not on screen; it shows: ${texts(a)}"); throw AssertionError() }
        when (t) {
            is Target.ViewTarget -> longTap(t.view)
            is Target.ComposeTarget -> composeAction(t.node, long = true)
        }
    }

    fun longTap(t: Target) {
        when (t) {
            is Target.ViewTarget -> longTap(t.view)
            is Target.ComposeTarget -> composeAction(t.node, long = true)
        }
    }

    fun longTap(v: View) {
        var t: View? = v
        while (t != null && !t.isLongClickable) t = t.parent as? View
        assertNotNull("nothing long-clickable at $v", t)
        t!!.performLongClick()
        idle()
    }

    fun setComposeText(a: Activity, text: String) {
        val node = composeNodes(root(a)).firstOrNull { it.config.contains(SemanticsActions.SetText) }
            ?: run { fail("no editable text node on screen"); throw AssertionError() }
        node.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(text))
        later(TAP_SETTLE_MS)
    }

    fun dialog(): Dialog? = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }

    fun alert(): AlertDialog? = dialog() as? AlertDialog

    fun dialogTexts(d: Dialog): List<String> {
        val out = ArrayList<String>()
        if (d is AlertDialog) {
            shadowOf(d).title?.toString()?.let { if (it.isNotEmpty()) out += it }
            shadowOf(d).message?.toString()?.let { if (it.isNotEmpty()) out += it }
            for (b in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
                d.getButton(b)?.takeIf { it.visibility == View.VISIBLE }?.text?.toString()?.let { if (it.isNotEmpty()) out += it }
            }
        }
        d.window?.decorView?.let { out += texts(it) }
        return out
    }

    fun lastToast(): String? = ShadowToast.getTextOfLatestToast()

    fun started(): android.content.Intent? = shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).nextStartedActivity

    fun fresh() {
        for (p in listOf("https", "http")) { System.setProperty("$p.proxyHost", "127.0.0.1"); System.setProperty("$p.proxyPort", "9") }
        app.tether.update.Updater::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    fun clearStarted() { while (started() != null) Unit }
}
