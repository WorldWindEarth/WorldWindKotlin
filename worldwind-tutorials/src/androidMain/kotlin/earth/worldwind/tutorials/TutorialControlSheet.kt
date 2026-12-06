package earth.worldwind.tutorials

import android.graphics.Color as AndroidColor
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.google.android.material.chip.ChipGroup
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.slider.TickVisibilityMode

/**
 * Tutorial controls in a bottom sheet over the globe: a peek row that stays visible and a body
 * revealed by dragging or tapping the handle. A narrow globe gets a full-width sheet that lifts the
 * floating button; a wide one a narrow sheet left of the floating button.
 */
class TutorialControlSheet(private val fragment: BasicGlobeFragment, private val globe: FrameLayout) {
    private val context = ContextThemeWrapper(globe.context, com.google.android.material.R.style.Theme_Material3_Dark)
    private val density = globe.resources.displayMetrics.density
    private var isWide: Boolean? = null
    private fun dp(value: Int) = (value * density).toInt()

    /** The row shown while the sheet is collapsed. */
    val peek = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), 0, dp(16), dp(4))
    }
    /** The controls shown when the sheet is expanded. */
    val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), 0, dp(16), dp(12))
    }
    private val handle = FrameLayout(context).apply {
        addView(View(context).apply {
            background = GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(0x99FFFFFF.toInt()) }
        }, FrameLayout.LayoutParams(dp(32), dp(4), Gravity.CENTER))
        contentDescription = "Show or hide the controls"
    }
    private val sheet = NestedScrollView(context).apply {
        isClickable = true // keeps touches on the sheet from reaching the globe
        background = GradientDrawable().apply { setColor(AndroidColor.argb(240, 30, 30, 34)) }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(handle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(HANDLE_DP)))
            addView(peek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(PEEK_ROW_DP)))
            addView(body)
        })
    }
    private val behavior = BottomSheetBehavior<NestedScrollView>().apply {
        peekHeight = dp(HANDLE_DP + PEEK_ROW_DP)
        isHideable = false
        isFitToContents = true
        state = BottomSheetBehavior.STATE_COLLAPSED
    }
    private val fab get() = fragment.activity?.findViewById<FloatingActionButton>(R.id.fab)
    private val coordinator = CoordinatorLayout(context)

    /** Adds the sheet to the globe; call once all rows are added. */
    fun attach() {
        coordinator.addView(sheet, CoordinatorLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.END // no vertical gravity: the behavior offsets the sheet from the top
            this.behavior = this@TutorialControlSheet.behavior
        })
        // The activity handles rotation itself, so the layout follows the globe's width
        globe.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val wide = (right - left) / density >= WIDE_SCREEN_DP
            if (wide != isWide) globe.post { applyLayout(wide) }
        }
        globe.addView(coordinator, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        handle.setOnClickListener {
            behavior.state = if (behavior.state == BottomSheetBehavior.STATE_EXPANDED) BottomSheetBehavior.STATE_COLLAPSED
            else BottomSheetBehavior.STATE_EXPANDED
        }
        behavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(view: View, newState: Int) = liftFab()
            override fun onSlide(view: View, slideOffset: Float) = liftFab()
        })
        // Posted: the behavior moves the sheet into place after the layout pass
        sheet.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sheet.post { liftFab() } }
    }

    private fun applyLayout(wide: Boolean) {
        isWide = wide
        (sheet.layoutParams as CoordinatorLayout.LayoutParams).let {
            it.width = if (wide) dp(WIDE_SHEET_DP) else ViewGroup.LayoutParams.MATCH_PARENT
            // Left of the floating button, which keeps its corner
            if (wide) it.setMargins(dp(8), dp(8), dp(FAB_CLEARANCE_DP), dp(8)) else it.setMargins(0, 0, 0, 0)
            sheet.layoutParams = it
        }
        val r = dp(16).toFloat()
        (sheet.background as GradientDrawable).cornerRadii =
            if (wide) FloatArray(8) { r } else floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        liftFab()
    }

    /** Puts the activity's floating button back; call from onDestroyView. */
    fun detach() { fab?.translationY = 0f }

    // Keeps the activity's floating button above a full-width sheet
    private fun liftFab() {
        val fab = fab ?: return
        val covered = if (isWide != false) 0 else (coordinator.height - sheet.top).coerceAtLeast(0)
        fab.translationY = -covered.toFloat()
    }

    /** A status line over the globe's top left corner: one line, tap to show all of it. */
    fun status() = TextView(context).apply {
        setTextColor(AndroidColor.WHITE)
        textSize = 12f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(8), dp(4), dp(8), dp(4))
        background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(AndroidColor.argb(150, 0, 0, 0)) }
        setOnClickListener { maxLines = if (maxLines == 1) Int.MAX_VALUE else 1 }
        globe.addView(this, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START
        ).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) })
    }

    /** A labelled single choice of buttons in the peek row. */
    fun segmented(text: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
        peek.addView(label(text), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val ids = options.map { View.generateViewId() }
        peek.addView(MaterialButtonToggleGroup(context).apply {
            isSingleSelection = true
            isSelectionRequired = true
            for ((i, option) in options.withIndex()) addView(
                MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    id = ids[i]
                    this.text = option
                    minWidth = dp(56)
                }
            )
            check(ids[selected])
            addOnButtonCheckedListener { _, id, checked -> if (checked) onSelect(ids.indexOf(id)) }
        })
    }

    /** A wrapping row of on/off chips in the body. */
    fun toggles(vararg items: Triple<String, Boolean, (Boolean) -> Unit>) {
        body.addView(ChipGroup(context).apply {
            for ((text, checked, onChange) in items) addView(Chip(context).apply {
                setChipDrawable(ChipDrawable.createFromAttributes(context, null, 0, com.google.android.material.R.style.Widget_Material3_Chip_Filter))
                this.text = text
                isCheckable = true
                isChecked = checked
                setOnCheckedChangeListener { _, value -> onChange(value) }
            })
        })
    }

    /** One row for a drawn layer: on/off, an optional colour, and its opacity. */
    fun layerRow(
        text: String, checked: Boolean, onToggle: (Boolean) -> Unit,
        opacity: Float, onOpacity: (Float) -> Unit,
        colors: List<Pair<String, Int>>? = null, color: Int = 0, onColor: (Int) -> Unit = {},
    ) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(label(text), LinearLayout.LayoutParams(dp(LABEL_DP), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(MaterialSwitch(context).apply {
            isChecked = checked
            contentDescription = text
            setOnCheckedChangeListener { _, value -> onToggle(value) }
        })
        val swatch = View(context)
        if (colors != null) {
            val circle = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                setStroke(dp(2), AndroidColor.WHITE)
            }
            swatch.background = circle
            swatch.contentDescription = "$text colour"
            swatch.setOnClickListener {
                PopupMenu(context, swatch).apply {
                    for ((i, c) in colors.withIndex()) menu.add(0, i, i, c.first)
                    setOnMenuItemClickListener { item ->
                        val picked = colors[item.itemId].second
                        circle.setColor(picked)
                        onColor(picked)
                        true
                    }
                }.show()
            }
        }
        row.addView(swatch, LinearLayout.LayoutParams(dp(SWATCH_DP), dp(SWATCH_DP)).apply { marginStart = dp(8) })
        val percent = label("${(opacity * 100).toInt()} %").apply { gravity = Gravity.END }
        row.addView(Slider(context).apply {
            valueFrom = 0f
            valueTo = 100f
            stepSize = 1f
            tickVisibilityMode = TickVisibilityMode.TICK_VISIBILITY_HIDDEN
            value = (opacity * 100).toInt().toFloat()
            addOnChangeListener { _, value, _ ->
                percent.text = "${value.toInt()} %"
                onOpacity(value / 100f)
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(percent, LinearLayout.LayoutParams(dp(PERCENT_DP), ViewGroup.LayoutParams.WRAP_CONTENT))
        body.addView(row)
    }

    private fun label(text: String) = TextView(context).apply {
        this.text = text
        setTextColor(AndroidColor.WHITE)
        textSize = 14f
    }

    companion object {
        private const val WIDE_SCREEN_DP = 600
        private const val WIDE_SHEET_DP = 380
        private const val FAB_CLEARANCE_DP = 88
        private const val HANDLE_DP = 20
        private const val PEEK_ROW_DP = 52
        private const val LABEL_DP = 64
        private const val SWATCH_DP = 24
        private const val PERCENT_DP = 44
    }
}
