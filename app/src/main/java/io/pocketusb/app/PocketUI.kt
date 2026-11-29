package io.pocketusb.app

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt

internal class PocketUI(val activity: Activity, val light: Boolean) {
    private fun tone(day: String, night: String) = Color.parseColor(if (light) day else night)
    val background = tone("#F6F7FB", "#10141F")
    val surface = tone("#FFFFFF", "#1A2131")
    val soft = tone("#E9EDF8", "#24304A")
    val outline = tone("#D4DBEA", "#34415B")
    val ink = tone("#17223A", "#F1F3FF")
    val muted = tone("#475771", "#ABB9D4")
    val accent = tone("#2747BA", "#B9CAFF")
    val onAccent = tone("#FFFFFF", "#142249")
    val red = tone("#A32C40", "#FDA7B5")
    val redSoft = tone("#F9E7EC", "#432935")

    val amber = tone("#80531C", "#F9CF91")
    val amberSoft = tone("#F8EBD5", "#483820")

    fun dp(n: Int) = (n * activity.resources.displayMetrics.density).roundToInt()

    fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; isBaselineAligned = false }

    fun label(value: CharSequence, size: Int, color: Int = ink, bold: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        includeFontPadding = false
        typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    fun icon(res: Int, color: Int = accent, size: Int = 24) = ImageView(activity).apply {
        setImageResource(res)
        setColorFilter(color)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun iconAction(res: Int, description: String, action: () -> Unit) = icon(res, accent, 48).apply {
        padding(this, 13, 13)
        setSurface(this, soft, 13, clickable = true)
        contentDescription = description
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        setOnClickListener { action() }
    }

    fun padding(view: View, horizontal: Int, vertical: Int) {
        view.setPadding(dp(horizontal), dp(vertical), dp(horizontal), dp(vertical))
    }

    private fun shape(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    fun setSurface(view: View, color: Int, radius: Int, stroke: Int? = null, clickable: Boolean = false) {
        val shape = shape(color, radius, stroke)
        view.background = if (clickable) RippleDrawable(ColorStateList.valueOf(0x267489BA), shape, null) else shape
    }

    fun add(parent: LinearLayout, view: View, top: Int = 0, width: Int = -1) {
        parent.addView(view, LinearLayout.LayoutParams(if (width < 0) width else dp(width), -2).apply {
            topMargin = dp(top)
        })
    }

    fun weight(parent: LinearLayout, view: View, start: Int = 0) {
        parent.addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(start) })
    }

    fun panel(parent: LinearLayout, top: Int = 12): LinearLayout = column().also {
        setSurface(it, surface, 18, outline)
        padding(it, 16, 15)
        add(parent, it, top)
    }

    fun divider(parent: LinearLayout, top: Int = 0) {
        parent.addView(View(activity).apply { setBackgroundColor(outline) },
            LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(top) })
    }

    fun title(parent: LinearLayout, title: String, subtitle: String? = null) {
        add(parent, label(title, 30, ink, true), 4)
        subtitle?.let { add(parent, label(it, 14, muted), 8) }
    }

    fun section(parent: LinearLayout, text: String) = add(parent, label(text, 18, ink, true), 22)

    enum class Kind { PRIMARY, TONAL, PLAIN, DANGER }

    fun button(text: String, kind: Kind = Kind.TONAL, action: () -> Unit): TextView {
        val fill = when (kind) {
            Kind.PRIMARY -> accent
            Kind.TONAL -> soft
            Kind.PLAIN -> Color.TRANSPARENT
            Kind.DANGER -> redSoft
        }
        val color = when (kind) {
            Kind.PRIMARY -> onAccent
            Kind.DANGER -> red
            else -> accent
        }
        return label(text, 15, color, true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            padding(this, 14, 9)
            setSurface(this, fill, 12, clickable = true)
            setOnClickListener { action() }
        }
    }


    fun toggle(title: String, checked: Boolean, change: (Boolean) -> Unit): CompoundButton =
        SettingsToggle(this, title, checked, change)

    fun choice(
        title: String, subtitle: String, symbol: Int, primary: Boolean = false, action: () -> Unit
    ) = row().apply {
        val color = if (primary) onAccent else ink
        setSurface(this, if (primary) accent else surface, 19, if (primary) null else outline, true)
        padding(this, 16, 17)
        val badge = icon(symbol, if (primary) onAccent else accent, 44)
        padding(badge, 10, 10)
        setSurface(badge, if (primary) (if (light) 0x26FFFFFF else 0x16142249) else soft, 12)
        addView(badge)
        val words = column().also { it.setPadding(dp(14), 0, dp(8), 0) }
        words.addView(label(title, 18, color, true))
        add(words, label(subtitle, 13, if (primary) color else muted), 5)
        weight(this, words)
        addView(icon(R.drawable.pu_forward, color, 21))
        setOnClickListener { action() }
    }

    fun item(title: String, subtitle: String, symbol: Int, action: () -> Unit) = row().apply {
        val thumb = icon(symbol, accent, 42)
        setSurface(thumb, soft, 12)
        padding(thumb, 10, 10)
        addView(thumb)
        val words = column().apply { setPadding(dp(12), 0, dp(8), 0) }
        words.addView(label(title, 16, ink, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        add(words, label(subtitle, 13, muted), 4)
        weight(this, words)
        addView(icon(R.drawable.pu_forward, muted, 20))
        padding(this, 4, 11)
        minimumHeight = dp(62)
        setSurface(this, Color.TRANSPARENT, 12, clickable = true)
        setOnClickListener { action() }
    }

    fun field(value: String, hintText: String, input: Int) = EditText(activity).apply {
        setSingleLine()
        inputType = input
        textSize = 16f
        setTextColor(ink)
        setHintTextColor(muted)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            textCursorDrawable = textCursorDrawable?.mutate()?.apply { setTint(accent) }
        }
        highlightColor = soft
        hint = hintText
        setText(value)
        setSurface(this, surface, 13, outline)
        padding(this, 14, 12)
        minHeight = dp(49)
    }

    fun meter(parent: LinearLayout, available: Long, total: Long) {
        val usedRatio = if (total > 0) (1.0 - available.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
        val track = FrameLayout(activity).apply { setSurface(this, soft, 5) }
        val bar = View(activity).apply { setSurface(this, accent, 5) }
        track.addView(bar, FrameLayout.LayoutParams(0, -1))
        track.addOnLayoutChangeListener { v, l, _, r, _, ol, _, or, _ ->
            if (r - l != or - ol || bar.width == 0 && usedRatio > 0) {
                val width = (v.width * usedRatio).roundToInt()
                if (width != bar.layoutParams.width) bar.layoutParams = FrameLayout.LayoutParams(width, -1)
            }
        }
        parent.addView(track, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(12) })
    }

    fun help(parent: LinearLayout, heading: String, explanation: String) {
        val view = row()
        weight(view, label(heading, 15, ink, true))
        view.addView(helpAction(heading, explanation))
        add(parent, view, 4)
    }

    fun helpAction(heading: String, explanation: String) =
        iconAction(R.drawable.pu_help, activity.getString(R.string.help_for, heading)) {
            showSheet(heading) { dialog, inside ->
                add(inside, label(explanation, 15, muted))
                add(inside, button(activity.getString(R.string.understood), Kind.PRIMARY) { dialog.dismiss() }, 18)
            }
        }

    fun showSheet(title: String, contents: (Dialog, LinearLayout) -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val outer = column()
        setSurface(outer, surface, 26)
        padding(outer, 20, 18)
        val handle = View(activity)
        setSurface(handle, outline, 3)
        outer.addView(handle, LinearLayout.LayoutParams(dp(28), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(14) })
        add(outer, label(title, 24, ink, true))
        val scroll = ScrollView(activity)
        val inside = column()
        padding(inside, 0, 14)
        scroll.addView(inside)
        add(outer, scroll)
        dialog.setContentView(outer)
        contents(dialog, inside)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            setWindowAnimations(R.style.PocketSheetMotion)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(if (light) 0.38f else 0.57f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.show()
        dialog.window?.setLayout(-1, -2)
    }
}


private class SettingsToggle(
    private val ui: PocketUI,
    title: String,
    checked: Boolean,
    change: (Boolean) -> Unit,
) : CompoundButton(ui.activity) {
    private val track = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val offTrack = Color.parseColor(if (ui.light) "#E1E6F2" else "#343E54")
    private val trackBorder = Color.parseColor(if (ui.light) "#66738D" else "#8795B2")
    private var position = if (checked) 1f else 0f
    private var animator: ValueAnimator? = null

    init {
        text = title
        setTextColor(ui.ink)
        textSize = 15f
        minHeight = ui.dp(54)
        gravity = Gravity.CENTER_VERTICAL
        buttonDrawable = null
        setPaddingRelative(ui.dp(4), ui.dp(4), ui.dp(68), ui.dp(4))
        ui.setSurface(this, Color.TRANSPARENT, 10, clickable = true)
        isClickable = true
        isChecked = checked
        setOnCheckedChangeListener { _, enabled ->
            animateThumb(if (enabled) 1f else 0f)
            change(enabled)
        }
    }

    override fun getAccessibilityClassName(): CharSequence = Switch::class.java.name

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val width = ui.dp(54).toFloat()
        val height = ui.dp(30).toFloat()
        val inset = ui.dp(4).toFloat()
        val left = if (rtl) inset else this.width - width - inset
        val top = (this.height - height) / 2
        val radius = height / 2
        track.set(left, top, left + width, top + height)

        paint.style = Paint.Style.FILL
        paint.color = if (isChecked) ui.accent else trackBorder
        canvas.drawRoundRect(track, radius, radius, paint)
        if (!isChecked) {
            val border = ui.dp(2).toFloat()
            track.inset(border, border)
            paint.color = offTrack
            canvas.drawRoundRect(track, radius - border, radius - border, paint)
        }

        val progress = if (rtl) 1f - position else position
        val thumbX = left + radius + (width - height) * progress
        paint.color = if (isChecked) ui.onAccent else ui.muted
        canvas.drawCircle(thumbX, top + radius, ui.dp(9).toFloat(), paint)
    }

    private fun animateThumb(target: Float) {
        animator?.cancel()
        if (!isLaidOut || !ValueAnimator.areAnimatorsEnabled()) {
            position = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(position, target).apply {
            duration = 140
            addUpdateListener {
                position = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        position = if (isChecked) 1f else 0f
        super.onDetachedFromWindow()
    }
}
