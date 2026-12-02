package com.example.xboxtv.stream

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * In-stream menu drawn inside the activity window and driven explicitly by gamepad/remote
 * input (Android dialogs live in a separate window that does not reliably receive gamepad keys).
 */
class OverlayMenu(private val context: Context, private val host: FrameLayout) {

    private var root: View? = null
    private var rows: List<TextView> = emptyList()
    private var scroller: ScrollView? = null
    private var selected = 0
    private var onSelect: ((Int) -> Unit)? = null
    private var onAdjust: ((index: Int, delta: Int, wrap: Boolean) -> Boolean)? = null
    private var details: MutableList<String?> = mutableListOf()
    private var detailView: TextView? = null
    private var cancelIndex = -1
    private var prev = GamepadFrame()
    private var lastNav = 0L

    val isShowing get() = root != null

    fun show(
        title: String, message: String?, options: List<String>, cancelIndex: Int,
        initialIndex: Int = 0,
        details: List<String?> = emptyList(),
        onAdjust: ((index: Int, delta: Int, wrap: Boolean) -> Boolean)? = null,
        onSelect: (Int) -> Unit,
    ) {
        dismiss(notify = false)
        this.onSelect = onSelect
        this.onAdjust = onAdjust
        this.details = options.indices.map { details.getOrNull(it) }.toMutableList()
        this.cancelIndex = cancelIndex
        selected = initialIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0))
        prev = GamepadFrame(a = true, b = true) // ignore the press that opened the menu

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 40, 48, 36)
            background = GradientDrawable().apply {
                cornerRadius = 24f
                setColor(Color.parseColor("#F2141619"))
                setStroke(4, Color.parseColor("#107C10"))
            }
        }
        card.addView(TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 24f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        if (!message.isNullOrBlank()) {
            card.addView(TextView(context).apply {
                text = message
                setTextColor(Color.parseColor("#C9D1D9"))
                textSize = 16f
                setPadding(0, 12, 0, 8)
            })
        }
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        rows = options.map { label ->
            TextView(context).apply {
                text = label
                textSize = 18f
                setPadding(28, 14, 28, 14)
                setTextColor(Color.WHITE)
            }.also { tv ->
                list.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 6 })
            }
        }
        // Long menus scroll and follow the selection (TV screens are only 1080 px tall).
        val sv = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            isFocusable = false
            addView(list)
        }
        val maxListHeight = (host.height.takeIf { it > 0 } ?: 1080) * 55 / 100
        val listHeight = if (options.size > 6) maxListHeight else LinearLayout.LayoutParams.WRAP_CONTENT
        card.addView(sv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, listHeight).apply { topMargin = 8 })
        scroller = sv
        // Explanation of the selected row (what it does, note for the current value).
        detailView = if (this.details.any { !it.isNullOrBlank() }) TextView(context).apply {
            setTextColor(Color.parseColor("#C9D1D9"))
            textSize = 15f
            minLines = 4
            setPadding(28, 16, 28, 0)
        }.also { card.addView(it) } else null
        card.addView(TextView(context).apply {
            text = if (onAdjust != null) "A conferma · ←→ cambia valore · B chiudi" else "A conferma · B annulla"
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 13f
            setPadding(0, 18, 0, 0)
        })
        val scrim = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#99000000"))
            addView(card, FrameLayout.LayoutParams(if (detailView != null) 960 else 760, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        host.addView(scrim, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root = scrim
        highlight()
    }

    fun dismiss(notify: Boolean = true) {
        val r = root ?: return
        host.removeView(r)
        root = null
        scroller = null
        detailView = null
        onAdjust = null
        if (notify && cancelIndex >= 0) onSelect?.invoke(cancelIndex)
        onSelect = null
    }

    fun move(delta: Int) {
        if (rows.isEmpty()) return
        selected = (selected + delta + rows.size) % rows.size
        highlight()
    }

    /** Changes the value of the selected row (settings rows), keeping the menu open. */
    fun adjust(delta: Int) {
        onAdjust?.invoke(selected, delta, false)
    }

    /** Replaces a row's label and explanation in place (no rebuild, no scroll jump). */
    fun update(index: Int, label: String, detail: String?) {
        rows.getOrNull(index)?.text = label
        if (index in details.indices) details[index] = detail
        if (index == selected) highlight()
    }

    fun confirm() {
        // A on a settings row cycles its value instead of closing the menu.
        if (onAdjust?.invoke(selected, 1, true) == true) return
        val cb = onSelect
        val idx = selected
        onSelect = null
        dismiss(notify = false)
        cb?.invoke(idx)
    }

    fun cancel() = dismiss(notify = true)

    /** Feed gamepad frames while the menu is open (edge-triggered). */
    fun onGamepad(f: GamepadFrame) {
        val now = System.currentTimeMillis()
        val up = f.dpadUp || f.leftY < -0.6f
        val down = f.dpadDown || f.leftY > 0.6f
        val wasUp = prev.dpadUp || prev.leftY < -0.6f
        val wasDown = prev.dpadDown || prev.leftY > 0.6f
        if (up && (!wasUp || now - lastNav > 300)) { move(-1); lastNav = now }
        if (down && (!wasDown || now - lastNav > 300)) { move(1); lastNav = now }
        val left = f.dpadLeft || f.leftX < -0.6f
        val right = f.dpadRight || f.leftX > 0.6f
        val wasLeft = prev.dpadLeft || prev.leftX < -0.6f
        val wasRight = prev.dpadRight || prev.leftX > 0.6f
        if (left && (!wasLeft || now - lastNav > 300)) { adjust(-1); lastNav = now }
        if (right && (!wasRight || now - lastNav > 300)) { adjust(1); lastNav = now }
        val confirm = f.a && !prev.a
        val back = f.b && !prev.b
        prev = f
        if (confirm) confirm() else if (back) cancel()
    }

    private fun highlight() {
        rows.forEachIndexed { i, tv ->
            tv.background = if (i == selected) GradientDrawable().apply {
                cornerRadius = 12f
                setColor(Color.parseColor("#107C10"))
            } else null
        }
        detailView?.text = details.getOrNull(selected) ?: ""
        val row = rows.getOrNull(selected) ?: return
        val sv = scroller ?: return
        sv.post {
            val top = row.top - row.height
            val bottom = row.bottom + row.height
            when {
                top < sv.scrollY -> sv.smoothScrollTo(0, maxOf(0, top))
                bottom > sv.scrollY + sv.height -> sv.smoothScrollTo(0, bottom - sv.height)
            }
        }
    }
}
