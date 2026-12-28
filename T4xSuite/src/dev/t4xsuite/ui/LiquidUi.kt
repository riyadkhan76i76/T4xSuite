package dev.t4xsuite.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.provider.Settings
import android.text.Spannable
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Presentation-only tokens and native components. Never owns traffic or session state. */
internal class LiquidColors(private val context: Context) {
    private fun token(name: String) = context.getColor(context.resources.getIdentifier("liquid_$name", "color", context.packageName))
    val background = token("background")
    val backgroundSecondary = token("background_secondary")
    val panel = token("surface")
    val glass = token("surface_secondary")
    val elevated = token("elevated")
    val editor = token("editor")
    val stroke = token("stroke")
    val foreground = token("text")
    val secondary = token("secondary")
    val muted = token("muted")
    val accent = token("accent")
    val cyan = token("cyan")
    val gold = token("gold")
    val success = token("success")
    val error = token("error")
    val selected = token("selected")
    val onAccent = token("on_accent")
    val ripple = token("ripple")
    val highlight = token("highlight")
    val materialTop = token("material_top")
    val materialBottom = token("material_bottom")
    val materialPrimary = token("material_primary")
    val materialDanger = token("material_danger")
    val materialDangerTop = token("material_danger_top")
    val materialDangerBottom = token("material_danger_bottom")
    val materialNeutral = token("material_neutral")
    val materialDisabled = token("material_disabled")
    val borderPrimary = token("border_primary")
    val borderDanger = token("border_danger")
    val borderNeutral = token("border_neutral")
    val innerHighlight = token("inner_highlight")
    val edgeHighlight = token("edge_highlight")
}

internal class LiquidUi(private val context: Context) {
    private companion object {
        const val DOCK_RADIUS_DP = 34
        const val DOCK_DOT_DP = 5
        const val WALLPAPER_SCRIM = "#A8080A0E"
        const val GLASS_TOP_ALPHA = 0xE0
        const val GLASS_BOTTOM_ALPHA = 0xD6
    }

    val colors = LiquidColors(context)
    // ConstantState shares immutable material definitions, never a View's pressed/ripple state.
    private val buttonMaterials = mutableMapOf<Int, Drawable.ConstantState>()
    fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
    fun dim(name: String) = context.resources.getDimensionPixelSize(context.resources.getIdentifier("liquid_$name", "dimen", context.packageName))
    fun css(color: Int) = "#%06X".format(java.util.Locale.ROOT, color and 0xFFFFFF)
    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    fun line(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    fun touch(weight: Float = 1f) = LinearLayout.LayoutParams(0, -2, weight)

    fun text(value: String, size: Int = 14, color: Int = colors.foreground, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        setLineSpacing(dp(2).toFloat(), 1f)
        when (size) {
            28 -> typography(this, "title")
            18 -> typography(this, "section")
            14 -> typography(this, "body")
            12 -> typography(this, "metadata")
        }
    }

    fun typography(view: TextView, token: String) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, dim("${token}_text").toFloat())
    }

    fun shape(color: Int, radius: Int = 18, border: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        border?.let { setStroke(dp(1), it) }
    }

    /** Original JPEG, center-cropped once per bounds change; shared by the root and dock sample. */
    fun wallpaper(): Drawable {
        val image = BitmapFactory.decodeResource(context.resources,
            context.resources.getIdentifier("bg_obsidian_vibe", "drawable", context.packageName),
            BitmapFactory.Options().apply { inScaled = false })
        return object : Drawable() {
            private val matrix = Matrix()
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            private val scrim = Paint().apply { color = Color.parseColor(WALLPAPER_SCRIM) }
            override fun onBoundsChange(bounds: Rect) {
                val scale = maxOf(bounds.width().toFloat() / image.width, bounds.height().toFloat() / image.height)
                matrix.setScale(scale, scale)
                matrix.postTranslate(bounds.left + (bounds.width() - image.width * scale) / 2,
                    bounds.top + (bounds.height() - image.height * scale) / 2)
            }
            override fun draw(canvas: Canvas) {
                val save = canvas.save()
                canvas.clipRect(bounds)
                canvas.drawBitmap(image, matrix, paint)
                canvas.drawRect(bounds, scrim)
                canvas.restoreToCount(save)
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
            override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
            @Suppress("OVERRIDE_DEPRECATION")
            override fun getOpacity() = PixelFormat.OPAQUE
        }
    }

    /** Native translucent fallback; no blur, bitmap capture, layout or session ownership. */
    private fun material(radius: Float, primary: Boolean = false, danger: Boolean = false, enabled: Boolean = true): Drawable {
        val inset = dim("material_inset")
        if (!enabled) return GradientDrawable().apply {
            setColor(this@LiquidUi.colors.materialDisabled)
            cornerRadius = radius
            setStroke(inset, this@LiquidUi.colors.stroke)
        }
        val tint = when { danger -> colors.materialDanger; primary -> colors.materialPrimary; else -> colors.materialNeutral }
        val border = when { danger -> colors.borderDanger; primary -> colors.borderPrimary; else -> colors.borderNeutral }
        val top = if (danger) colors.materialDangerTop else colors.materialTop
        val bottom = if (danger) colors.materialDangerBottom else colors.materialBottom
        val base = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf((top and 0x00FFFFFF) or (GLASS_TOP_ALPHA shl 24),
                (bottom and 0x00FFFFFF) or (GLASS_BOTTOM_ALPHA shl 24))).apply {
            cornerRadius = radius
            setStroke(inset, border)
        }
        val reflection = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(tint, Color.TRANSPARENT, Color.TRANSPARENT)).apply { cornerRadius = radius }
        val inner = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = (radius - inset).coerceAtLeast(0f)
            setStroke(inset, this@LiquidUi.colors.innerHighlight)
        }
        val depth = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, Color.parseColor("#18080A0E"))).apply { cornerRadius = radius }
        // A rounded, inset stroke fades down naturally; never a rectangular 1dp strip.
        val edge = RoundedSpecular((radius - inset).coerceAtLeast(0f), inset.toFloat(), colors.edgeHighlight)
        return LayerDrawable(arrayOf(base, reflection, inner, depth, edge)).apply {
            setPaddingMode(LayerDrawable.PADDING_MODE_STACK)
            setLayerInset(2, inset, inset, inset, inset)
            setLayerInset(4, inset, inset, inset, inset)
        }
    }

    private class RoundedSpecular(private val radius: Float, private val stroke: Float, private val highlight: Int) : Drawable() {
        private val rect = RectF()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke }
        override fun onBoundsChange(bounds: Rect) {
            rect.set(bounds)
            rect.inset(stroke / 2, stroke / 2)
            paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom,
                intArrayOf(highlight, Color.TRANSPARENT, Color.TRANSPARENT), floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
        }
        override fun draw(canvas: Canvas) = canvas.drawRoundRect(rect, radius, radius, paint)
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
        override fun getConstantState(): ConstantState = object : ConstantState() {
            override fun newDrawable(): Drawable = RoundedSpecular(radius, stroke, highlight)
            override fun getChangingConfigurations() = 0
        }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    fun glass(radius: Float = dim("panel_radius").toFloat()) = material(radius)

    fun addressGo(click: () -> Unit) = button("Go", click = click).apply {
        minWidth = dp(48)
        minHeight = dim("touch_target")
        textSize = 13f
        includeFontPadding = false
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(8), 0, dp(8), 0)
        background = RippleDrawable(ColorStateList.valueOf(colors.ripple), null, shape(Color.WHITE, 24))
        elevation = 0f
    }

    fun browserModeChip() = browserChip("Mobile") {}

    fun browserClearDataChip(click: () -> Unit) = browserChip("Clear Data", danger = true, click = click).apply {
        contentDescription = "Clear Data. Clear this app's browser data for all sites."
    }

    fun browserSourceChip(click: () -> Unit) = browserChip("Source", click = click)

    fun browserEngineChip(click: () -> Unit) = text("▾", 12, colors.secondary).apply {
        gravity = Gravity.CENTER
        minWidth = dp(48); minHeight = dp(48)
        includeFontPadding = false
        setSingleLine(true)
        setPadding(dp(8), 0, dp(8), 0)
        compoundDrawablePadding = dp(4)
        backgroundTintList = null
        background = object : InsetDrawable(RippleDrawable(ColorStateList.valueOf(colors.ripple),
            shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt()), shape(Color.WHITE, 14)),
            0, dp(9), 0, dp(9)) {
            override fun getPadding(padding: Rect): Boolean { padding.setEmpty(); return false }
        }
        isFocusable = true
        LiquidMotion.press(this)
        setOnClickListener { click() }
    }

    fun browserRefreshChip(click: () -> Unit) = android.widget.ImageButton(context).apply {
        val ink = ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(0xFF8E9BAE.toInt(), 0xFFD6B56D.toInt()))
        val icon = context.getDrawable(context.resources.getIdentifier("ic_liquid_refresh", "drawable", context.packageName))!!.mutate()
        setImageDrawable(LayerDrawable(arrayOf(icon)).apply {
            setLayerSize(0, dp(15), dp(15))
            setLayerGravity(0, Gravity.CENTER)
        })
        scaleType = ImageView.ScaleType.CENTER
        imageTintList = ink
        minimumWidth = dp(48); minimumHeight = dp(48)
        setPadding(0, 0, 0, 0)
        backgroundTintList = null
        background = object : InsetDrawable(RippleDrawable(ColorStateList.valueOf(colors.ripple),
            shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt()), shape(Color.WHITE, 14)),
            0, dp(9), 0, dp(9)) {
            override fun getPadding(padding: Rect): Boolean { padding.setEmpty(); return false }
        }
        elevation = 0f
        contentDescription = "Refresh page"
        isFocusable = true
        LiquidMotion.press(this)
        setOnClickListener { click() }
    }

    /** Browser-only 30dp flat visuals; native targets remain at least 48dp high. */
    private fun browserChip(label: String, danger: Boolean = false, click: () -> Unit) =
        inlineToolbarButton(label, inset = 9, danger = danger, click = click).apply {
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(7), 0, dp(7), 0)
        }

    /** History toolbar only: compact visuals; labels may wrap instead of clipping. */
    fun historyToolbarButton(label: String, click: () -> Unit) = inlineToolbarButton(label, inset = 7, click = click)

    /** History protocol filter: 28dp visual pill inside the unchanged 48dp target. */
    fun historyProtocolPill(label: String, selected: Boolean, click: () -> Unit) =
        text(label, 12, colors.foreground, true).apply {
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setLineSpacing(0f, 1f)
            setSingleLine(true)
            minWidth = dim("touch_target")
            minHeight = dim("touch_target")
            setPadding(dp(9), 0, dp(9), 0)
            isClickable = true
            isFocusable = true
            contentDescription = "$label protocol filter"
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info); info.className = "android.widget.Button"
                }
            }
            styleHistoryProtocolPill(this, selected)
            setOnClickListener { click() }
            LiquidMotion.press(this)
        }

    fun styleHistoryProtocolPill(view: TextView, selected: Boolean) {
        view.isSelected = selected
        val fill = if (selected) 0xFFD6B56D.toInt() else 0xFF141922.toInt()
        val border = if (selected) 0xFFD6B56D.toInt() else 0xFF232B38.toInt()
        val ink = if (selected) 0xFF080A0E.toInt() else 0xFFC5D0DC.toInt()
        view.setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(colors.muted, ink)))
        view.background = object : InsetDrawable(RippleDrawable(ColorStateList.valueOf(colors.ripple),
            shape(fill, 14, border), shape(Color.WHITE, 14)), 0, dp(10), 0, dp(10)) {
            override fun getPadding(padding: Rect): Boolean { padding.setEmpty(); return false }
        }
        view.elevation = 0f
    }

    /** History-card text actions retain the shared 48dp accessible target. */
    fun historyCardButton(label: String, click: () -> Unit) = inlineToolbarButton(label, inset = 9, click = click).apply {
        val fill = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(colors.background, 6, colors.stroke))
            addState(intArrayOf(), shape(colors.background, 6, colors.stroke))
        }
        background = object : InsetDrawable(RippleDrawable(ColorStateList.valueOf(colors.ripple), fill, shape(Color.WHITE, 6)),
            0, dp(9), 0, dp(9)) {
            override fun getPadding(padding: Rect): Boolean { padding.setEmpty(); return false }
        }
    }

    /** Two-way History inspector segment: 28dp visual inside a 48dp touch target. */
    fun historyInspectorTab(label: String, selected: Boolean, click: () -> Unit) = cardTextButton(label, click = click).apply {
        styleCardTextButton(this, selected = selected)
    }

    /** Scoped card actions: flat 28dp visuals, 12sp text and unchanged 48dp targets. */
    fun cardTextButton(label: String, primary: Boolean = false, workbench: Boolean = false, danger: Boolean = false, click: () -> Unit) =
        inlineToolbarButton(label, inset = 10, click = click).apply { styleCardTextButton(this, primary = primary, workbench = workbench, danger = danger) }

    fun styleCardTextButton(view: TextView, selected: Boolean = false, primary: Boolean = false, workbench: Boolean = false, danger: Boolean = false) {
        view.isSelected = selected
        view.setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(colors.muted, if (danger) colors.error else if (selected || primary) colors.accent else colors.foreground)))
        val stroke = if (workbench) 0xFF232B38.toInt() else colors.stroke
        val fill = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(colors.background, 6, stroke))
            addState(intArrayOf(), shape(if (selected) { if (workbench) 0xFF0F141D.toInt() else colors.panel } else colors.background, 6, stroke))
        }
        view.background = object : InsetDrawable(RippleDrawable(ColorStateList.valueOf(colors.ripple), fill, shape(Color.WHITE, 6)),
            0, dp(10), 0, dp(10)) {
            override fun getPadding(padding: Rect): Boolean { padding.setEmpty(); return false }
        }
    }

    /** Proxy-only compact solid controls: 40dp visuals inside 48dp native targets. */
    fun proxyControlButton(label: String, selected: Boolean = false, primary: Boolean = false,
                           danger: Boolean = false, click: () -> Unit) = inlineToolbarButton(label, inset = 4, danger = danger, click = click).apply {
        styleProxyControlButton(this, selected, primary, danger)
    }

    fun styleProxyControlButton(view: TextView, selected: Boolean = false, primary: Boolean = false, danger: Boolean = false, toggle: Boolean = false) {
        view.isSelected = selected
        val ink = when { danger -> colors.error; primary -> colors.onAccent; selected -> colors.accent; else -> colors.foreground }
        view.setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(colors.muted, ink)))
        val fill = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(0xFF080A0E.toInt(), 6, 0xFF232B38.toInt()))
            addState(intArrayOf(), shape(if (selected) 0xFF0F141D.toInt() else 0xFF080A0E.toInt(), 6, 0xFF232B38.toInt()))
        }
        view.background = object : InsetDrawable(RippleDrawable(ColorStateList.valueOf(colors.ripple), fill, shape(Color.WHITE, 6)),
            0, dp(4), 0, dp(4)) {
            override fun getPadding(padding: Rect): Boolean { padding.setEmpty(); return false }
        }
        if (toggle) {
            val indicator = shape(if (selected) colors.accent else colors.muted, 4).apply {
                setBounds(0, 0, dp(8), dp(8))
            }
            view.setCompoundDrawablesRelative(null, null, indicator, null)
            view.compoundDrawablePadding = dp(8)
        }
    }

    /** Sitemap card only: 34dp pills inside disjoint 48dp native targets. */
    fun sitemapControlButton(label: String, primary: Boolean = false, danger: Boolean = false, click: () -> Unit) =
        inlineToolbarButton(label, inset = 7, click = click).apply {
            textSize = 11.5f; typeface = Typeface.DEFAULT_BOLD
            setSingleLine(true)
            styleSitemapControlButton(this, primary = primary, danger = danger)
        }

    fun styleSitemapControlButton(view: TextView, selected: Boolean = false, primary: Boolean = false, danger: Boolean = false) {
        view.isSelected = selected
        val ink = when { primary -> 0xFF080A0E.toInt(); danger -> 0xFFE06C75.toInt(); selected -> 0xFFD6B56D.toInt(); else -> 0xFFC5D0DC.toInt() }
        val fill = when { primary -> 0xFFD6B56D.toInt(); danger -> 0xFF261517.toInt(); else -> 0xFF141922.toInt() }
        val border = when { primary || selected -> 0xFFD6B56D.toInt(); danger -> 0xFF6B3236.toInt(); else -> 0xFF232B38.toInt() }
        view.setTextColor(ink)
        view.background = object : InsetDrawable(RippleDrawable(ColorStateList.valueOf(colors.ripple),
            shape(fill, 8, border), shape(Color.WHITE, 8)), 0, dp(7), 0, dp(7)) {
            override fun getPadding(padding: Rect): Boolean { padding.setEmpty(); return false }
        }
    }

    /** Opaque obsidian surface reserved for Proxy-tab blocks. */
    fun proxySurface() = GradientDrawable().apply {
        setColor(0xFF0F141D.toInt())
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), 0xFF232B38.toInt())
    }

    private fun inlineToolbarButton(label: String, inset: Int, danger: Boolean = false, click: () -> Unit) =
        button(label, danger = danger, click = click).apply {
        minWidth = dim("touch_target"); minHeight = dim("touch_target")
        textSize = 12f
        includeFontPadding = false
        setLineSpacing(0f, 1f)
        setHorizontallyScrolling(false)
        ellipsize = null
        setPadding(dp(8), 0, dp(8), 0)
        val fill = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(colors.background, 6))
            addState(intArrayOf(), shape(if (danger) colors.background else colors.panel, 6))
        }
        val ripple = if (danger) Color.parseColor("#30000000") else colors.ripple
        background = object : InsetDrawable(RippleDrawable(ColorStateList.valueOf(ripple), fill, shape(Color.WHITE, 6)),
            0, dp(inset), 0, dp(inset)) {
            override fun getPadding(padding: Rect): Boolean { padding.setEmpty(); return false }
        }
        elevation = 0f
    }

    /** Sibling of the route host: only its background is blurred, never the tabs. */
    fun dock(wallpaperHost: View, wallpaper: Drawable) = object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // Match-parent decorative layers must not make a wrap-height dock fill the screen.
            val items = getChildAt(childCount - 1)
            measureChildWithMargins(items, widthMeasureSpec, 0, heightMeasureSpec, 0)
            val height = resolveSize(items.measuredHeight, heightMeasureSpec)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        }
    }.apply {
        val radius = dp(DOCK_RADIUS_DP).toFloat()
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
                outline.alpha = 1f
            }
        }
        clipChildren = false // The capsule outline, not the child bounds, clips the overscanned blur.
        clipToOutline = true
        elevation = dp(10).toFloat()
        // Overscan supplies real neighbouring pixels to the blur, avoiding a dark capsule edge.
        if (Build.VERSION.SDK_INT >= 31) {
            val overscan = dp(24)
            addView(DockWallpaper(context, wallpaperHost, wallpaper, dp(18).toFloat()), FrameLayout.LayoutParams(-1, -1).apply {
                setMargins(-overscan, -overscan, -overscan, -overscan)
            })
        }
        // Worst-case white backing on the fallback path still leaves enabled dock text >= 4.5:1.
        val base = shape(Color.parseColor("#E0080A0E"), DOCK_RADIUS_DP)
        val sheen = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.parseColor("#0CFFFFFF"), Color.parseColor("#08D6B56D"), Color.TRANSPARENT)).apply {
            cornerRadius = radius
        }
        val frost = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#06000000"), Color.TRANSPARENT, Color.parseColor("#18080A0E"))).apply {
            cornerRadius = radius
        }
        // The same rich translucent material is also the API 29–30/software fallback.
        addView(View(context).apply {
            background = LayerDrawable(arrayOf(base, sheen, frost))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(-1, -1))
        foreground = DockRim(radius, dp(1).toFloat())
    }

    fun dockItems(dock: FrameLayout): LinearLayout {
        val items = row().apply { setPadding(dp(5), dp(5), dp(5), dp(5)) }
        val scroll = android.widget.HorizontalScrollView(context).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(items, FrameLayout.LayoutParams(-2, -2))
        }
        val resizeSlots = {
            val count = items.childCount
            val available = scroll.width - items.paddingLeft - items.paddingRight
            if (count > 0 && available > 0) {
                val slot = maxOf(dp(60), available / count)
                for (index in 0 until count) {
                    val child = items.getChildAt(index)
                    val params = child.layoutParams as? LinearLayout.LayoutParams ?: continue
                    if (params.width != slot || params.weight != 0f) {
                        params.width = slot
                        params.weight = 0f
                        child.layoutParams = params
                    }
                }
            }
        }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> resizeSlots() }
        items.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> resizeSlots() }
        scroll.post { resizeSlots() }
        dock.addView(scroll, FrameLayout.LayoutParams(-1, -2))
        return items
    }

    fun dockItem(view: TextView) {
        // Symmetric padding centers the icon/label body. The dot never participates in measurement.
        val indicator = DockIndicator(dp(DOCK_DOT_DP), colors.accent, view, dp(4))
        view.background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#30000000")), indicator.halo,
            shape(colors.highlight, DOCK_RADIUS_DP))
        view.foreground = indicator
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = indicator.finish()
        })
    }

    fun selectDockItem(view: TextView, selected: Boolean, animate: Boolean) {
        (view.foreground as? DockIndicator)?.select(view, selected, animate)
    }

    /** Sample only the static root wallpaper; never draw or observe the route tree. API 31+ only. */
    private class DockWallpaper(context: Context, private val wallpaperHost: View,
                                private val wallpaper: Drawable, private val blur: Float) : View(context) {
        private val sourceLocation = IntArray(2)
        private val glassLocation = IntArray(2)
        private var offsetX = Int.MIN_VALUE
        private var offsetY = Int.MIN_VALUE
        private var sourceWidth = 0
        private var sourceHeight = 0
        private var observer: ViewTreeObserver? = null
        private val positionListener = ViewTreeObserver.OnGlobalLayoutListener { alignWallpaper() }

        init { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }

        private fun alignWallpaper() {
            wallpaperHost.getLocationInWindow(sourceLocation)
            getLocationInWindow(glassLocation)
            val x = sourceLocation[0] - glassLocation[0]
            val y = sourceLocation[1] - glassLocation[1]
            val w = wallpaperHost.width
            val h = wallpaperHost.height
            if (offsetX == x && offsetY == y && sourceWidth == w && sourceHeight == h) return
            offsetX = x; offsetY = y
            sourceWidth = w; sourceHeight = h
            invalidate()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            observer = viewTreeObserver.also { it.addOnGlobalLayoutListener(positionListener) }
            alignWallpaper()
            if (Build.VERSION.SDK_INT >= 31) setRenderEffect(RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP))
        }

        override fun onDraw(canvas: Canvas) {
            if (!canvas.isHardwareAccelerated || sourceWidth == 0 || sourceHeight == 0) return
            val save = canvas.save()
            canvas.translate(offsetX.toFloat(), offsetY.toFloat())
            wallpaper.draw(canvas)
            canvas.restoreToCount(save)
        }

        override fun onDetachedFromWindow() {
            observer?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(positionListener)
            observer = null
            if (Build.VERSION.SDK_INT >= 31) setRenderEffect(null)
            super.onDetachedFromWindow()
        }
    }

    /** Crisp, top-lit 1dp rim above both the sampled background and tab content. */
    private class DockRim(private val radius: Float, private val stroke: Float) : Drawable() {
        private val rect = RectF()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke }
        override fun onBoundsChange(bounds: Rect) {
            rect.set(bounds)
            rect.inset(stroke / 2, stroke / 2)
            paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom,
                Color.parseColor("#40FFFFFF"), Color.parseColor("#10FFFFFF"), Shader.TileMode.CLAMP)
        }
        override fun draw(canvas: Canvas) = canvas.drawRoundRect(rect, radius, radius, paint)
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
        @Suppress("OVERRIDE_DEPRECATION") // Required Drawable contract on the supported older APIs.
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** One progress value crossfades/scales the active radial halo and glowing dot together. */
    private class DockIndicator(private val size: Int, private val color: Int, private val tab: TextView, private val gap: Int) : Drawable() {
        private var active = false
        private var animator: ValueAnimator? = null
        private var progress = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
        private var opacity = 255
        val halo: Drawable = object : Drawable() {
            private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            private val rect = RectF()
            override fun onBoundsChange(bounds: Rect) {
                rect.set(bounds.left.toFloat(), bounds.top + bounds.height() * .06f,
                    bounds.right.toFloat(), bounds.bottom - bounds.height() * .06f)
                val gradient = RadialGradient(0f, 0f, 1f,
                    intArrayOf(Color.parseColor("#28D6B56D"), Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
                gradient.setLocalMatrix(Matrix().apply {
                    setScale(rect.width() / 2, rect.height() / 2)
                    postTranslate(rect.centerX(), rect.centerY())
                })
                haloPaint.shader = gradient
            }
            override fun draw(canvas: Canvas) {
                if (progress == 0f) return
                haloPaint.alpha = (255 * progress).toInt()
                val save = canvas.save()
                val scale = .85f + .15f * progress
                canvas.scale(scale, scale, rect.centerX(), rect.centerY())
                canvas.drawOval(rect, haloPaint)
                canvas.restoreToCount(save)
            }
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(filter: ColorFilter?) = Unit
            override fun getOpacity() = PixelFormat.TRANSLUCENT
        }

        init {
            glow.shader = RadialGradient(0f, 0f, size * .8f,
                intArrayOf(Color.parseColor("#70D6B56D"), Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
        }

        override fun draw(canvas: Canvas) {
            if (progress == 0f) return
            val icon = tab.compoundDrawables[1]
            val bodyHeight = (icon?.bounds?.height() ?: 0) + tab.compoundDrawablePadding + (tab.layout?.height ?: tab.lineHeight)
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY() + bodyHeight / 2f + gap
            val save = canvas.save()
            canvas.translate(cx, cy)
            val scale = .72f + .28f * progress
            canvas.scale(scale, scale)
            glow.alpha = (opacity * progress).toInt()
            canvas.drawCircle(0f, 0f, size * .8f, glow)
            paint.color = color
            paint.alpha = (opacity * progress).toInt()
            canvas.drawCircle(0f, 0f, size / 2f, paint)
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) { opacity = alpha; invalidateSelf() }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; glow.colorFilter = filter; invalidateSelf() }
        @Suppress("OVERRIDE_DEPRECATION") // Required Drawable contract on the supported older APIs.
        override fun getOpacity() = PixelFormat.TRANSLUCENT

        private fun show(value: Float) {
            progress = value
            invalidateSelf()
            halo.invalidateSelf()
        }

        fun select(view: View, selected: Boolean, animate: Boolean) {
            if (active == selected && animate) return
            active = selected
            animator?.cancel()
            animator = null
            val target = if (selected) 1f else 0f
            if (!animate || progress == target || !view.isShown || !view.isAttachedToWindow || !LiquidMotion.enabled(view)) {
                show(target)
                return
            }
            animator = ValueAnimator.ofFloat(progress, target).apply {
                duration = LiquidMotion.TAB
                interpolator = DecelerateInterpolator()
                addUpdateListener { show(it.animatedValue as Float) }
                start()
            }
        }

        fun finish() {
            animator?.cancel()
            animator = null
            show(if (active) 1f else 0f)
        }
    }

    /** Native parent inset, not HTML padding or transforms: the full page ends above the dock. */
    fun browserViewport(webView: View) = DockBrowserViewport(context, webView, this)

    class DockBrowserViewport(context: Context, browser: View, private val ui: LiquidUi) : FrameLayout(context) {
        private val window = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        private val chrome = ui.row().apply { visibility = View.GONE; setPadding(ui.dp(9), ui.dp(5), ui.dp(9), ui.dp(5)) }
        private val content = FrameLayout(context)
        private var desktop = false
        init {
            clipToPadding = true
            repeat(3) { index ->
                chrome.addView(View(context).apply {
                    background = ui.shape(Color.argb(100 - index * 15, 214, 181, 109), 3)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(ui.dp(6), ui.dp(6)).apply { marginEnd = ui.dp(5) })
            }
            chrome.addView(ui.text("DESKTOP VIEWPORT", 10, ui.colors.secondary, true).apply {
                gravity = Gravity.END; letterSpacing = .09f
            }, LinearLayout.LayoutParams(0, -2, 1f))
            window.addView(chrome, LinearLayout.LayoutParams(-1, -2))
            content.addView(browser, FrameLayout.LayoutParams(-1, -1))
            window.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(window, FrameLayout.LayoutParams(-1, -1))
        }

        fun setDockClearance(clearance: Int) {
            if (paddingBottom == clearance) return
            setPadding(0, 0, 0, clearance)
        }

        /** Presentation only, called on the explicit mode tap; never reparents/reloads a WebView. */
        fun setDesktopMode(enabled: Boolean) {
            if (desktop == enabled) return
            desktop = enabled
            chrome.visibility = if (enabled) View.VISIBLE else View.GONE
            window.background = if (enabled) ui.glass(ui.dp(18).toFloat()) else null
            val inset = if (enabled) ui.dp(3) else 0
            window.setPadding(inset, inset, inset, inset)
            content.background = if (enabled) ui.shape(ui.colors.background, 15) else null
            content.clipToOutline = enabled
        }
    }

    fun addressCapsule() = AddressCapsule(context, dim("address_radius").toFloat())

    /** Browser-only address surface; clips its progress line and ripple to the rounded capsule. */
    class AddressCapsule(context: Context, private val radius: Float) : FrameLayout(context) {
        private val density = resources.displayMetrics.density
        private fun pixels(value: Float) = (value * density + .5f).toInt()
        private val surface = GradientDrawable().apply {
            setColor(0xFF0F141D.toInt())
            cornerRadius = radius
            setStroke(pixels(1f), 0xFF232B38.toInt())
        }

        init {
            background = surface
            minimumHeight = pixels(48f)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }
        }

        fun setVisualState(typing: Boolean, loaded: Boolean, secure: Boolean,
                           icon: ImageView, input: EditText, go: TextView) {
            val gold = 0xFFC9A227.toInt()
            val muted = 0xFF8E9BAE.toInt()
            val bright = 0xFFF2F4F7.toInt()
            val border = when {
                typing -> gold
                loaded && secure -> 0xFF3A3424.toInt()
                else -> 0xFF232B38.toInt()
            }
            val stroke = pixels(if (typing) 1.5f else 1f)
            surface.setStroke(stroke, border)
            surface.invalidateSelf()
            input.setTextColor(if (typing || loaded) bright else muted)
            input.setHintTextColor(muted)
            go.setTextColor(if (typing || loaded) gold else muted)
            icon.setImageResource(resources.getIdentifier(
                if (loaded && secure && !typing) "ic_liquid_lock" else "ic_liquid_search",
                "drawable", context.packageName))
            icon.imageTintList = ColorStateList.valueOf(gold)
        }
    }

    // Workbench controls reuse OBSIDIAN buttons/materials, including 48dp hit targets.
    fun workbenchStrip(vararg controls: View) = android.widget.HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(row().apply { controls.forEach { control ->
            addView(control, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        } })
    }

    fun workbenchField(label: String, value: String = "", limit: Int = 256 * 1024) = android.widget.EditText(context).apply {
        hint = label; contentDescription = label
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        filters = arrayOf(android.text.InputFilter.LengthFilter(limit))
        editor(this); minHeight = dp(48); minLines = 2; maxLines = 7
        setText(value.take(limit))
    }

    fun workbenchTab(label: String, selected: Boolean, showClose: Boolean, click: () -> Unit, close: () -> Unit) = row().apply {
        layoutDirection = View.LAYOUT_DIRECTION_LTR // Close stays at the distinct right edge.
        setOnClickListener { click() } // Any unoccupied pill-body space selects, never closes.
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO // Children expose select/close separately.
        val number = repeaterPill(label, if (selected) "selected" else "normal", click).apply {
            minWidth = dp(28)
            setPadding(dp(12), 0, dp(8), 0)
            gravity = Gravity.CENTER
            setSingleLine(true); includeFontPadding = false
            isSelected = selected
            contentDescription = "Repeater tab $label"
        }
        // Disjoint native child targets: selection cannot dispatch a click to Close.
        number.background = null
        val numberWidth = maxOf(dp(48), kotlin.math.ceil(number.paint.measureText(label)).toInt() + dp(20))
        addView(number, LinearLayout.LayoutParams(numberWidth, dp(48)))
        val closeButton = if (showClose) repeaterPill("×") { close() }.apply {
            minWidth = dp(28)
            setPadding(dp(8), 0, dp(8), 0)
            gravity = Gravity.CENTER
            alpha = 0.75f
            isClickable = true // Consumes its own gesture; no parent selection fall-through.
            setSingleLine(true); includeFontPadding = false
            background = null
            setTextColor(if (selected) Color.parseColor("#080A0E") else Color.parseColor("#F2F4F7"))
            contentDescription = "Close Repeater tab $label"
        } else null
        if (closeButton != null) addView(closeButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        // Fill the hit width visually: no hidden horizontal gutters inflating inter-pill gaps.
        background = sessionPillBackground(selected, 0, 0)
    }

    fun repeaterSessionAdd(click: () -> Unit) = repeaterPill("+", click = click).apply {
        minWidth = dp(28); textSize = 13f
        setPadding(dp(10), 0, dp(10), 0)
        setSingleLine(true); includeFontPadding = false
        background = sessionPillBackground(false, 0, 0)
    }

    // Session-strip only: 28dp visual height, unchanged fills/ripple and 48dp hit height.
    private fun sessionPillBackground(selected: Boolean, left: Int, right: Int): Drawable {
        val fill = Color.parseColor(if (selected) "#D6B56D" else "#1E2733")
        val solid = GradientDrawable().apply { setColor(fill); cornerRadius = dp(14).toFloat() }
        val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(14).toFloat() }
        return object : InsetDrawable(RippleDrawable(ColorStateList.valueOf(0x20000000), solid, mask), left, dp(10), right, dp(10)) {
            // Visual insets must not become layout padding or start a relayout feedback loop.
            override fun getPadding(padding: Rect): Boolean { padding.setEmpty(); return false }
        }
    }

    fun diffText(lines: List<Pair<Char, String>>): android.text.SpannedString {
        val result = android.text.SpannableStringBuilder()
        for ((kind, line) in lines) {
            val start = result.length
            result.append(kind).append(' ').append(line).append('\n')
            if (kind != ' ') result.setSpan(android.text.style.ForegroundColorSpan(if (kind == '+') colors.success else colors.error),
                start, result.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return android.text.SpannedString(result)
    }
    // End workbench controls.

    // Repeater-only solid chrome and local HTTP input pad. Shared buttons stay untouched.
    fun repeaterPill(label: String, kind: String = "normal", click: () -> Unit) = text(label, 12, colors.foreground, true).apply {
        gravity = Gravity.CENTER
        minWidth = dp(48); minHeight = dp(48)
        setPadding(dp(12), 0, dp(12), 0)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        isFocusable = true
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info); info.className = "android.widget.Button"
            }
        }
        styleRepeaterPill(this, kind)
        setOnClickListener { click() }
        LiquidMotion.press(this)
    }

    fun styleRepeaterPill(view: TextView, kind: String = "normal") {
        val fill = Color.parseColor(when (kind) { "send", "selected" -> "#D6B56D"; "cancel" -> "#E06C75"; "rotate" -> "#223042"; else -> "#1E2733" })
        val ink = Color.parseColor(when (kind) { "send", "selected", "cancel" -> "#080A0E"; "rotate" -> "#78B9E8"; else -> "#F2F4F7" })
        view.setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(colors.muted, ink)))
        // 36dp visual solid pill inside a 48dp minimum hit target; no border/elevation.
        val solid = GradientDrawable().apply { setColor(fill); cornerRadius = dp(8).toFloat() }
        val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(8).toFloat() }
        view.background = android.graphics.drawable.InsetDrawable(RippleDrawable(ColorStateList.valueOf(0x20000000), solid, mask), 0, dp(6), 0, dp(6))
        view.elevation = 0f
    }

    data class HttpPadGeometry(var widthDp: Int = 540, var heightDp: Int = 280, var x: Float = .5f, var y: Float = 1f)

    fun httpPad(geometry: HttpPadGeometry, key: (String) -> Unit, changed: () -> Unit): FrameLayout {
        val pad = FrameLayout(context).apply {
            background = glass(dp(22).toFloat()); clipToOutline = true
            isClickable = true // Blank pad space must not edit the request underneath.
            contentDescription = "In-app floating HTTP keyboard overlay. Drag or resize without changing editor sizes."
        }
        val content = column().apply { setPadding(dp(4), dp(4), dp(4), dp(4)) }
        pad.addView(content, FrameLayout.LayoutParams(-1, -1))
        val keys = mutableListOf<TextView>()
        fun keyButton(label: String, action: () -> Unit) = repeaterPill(label, click = action).apply {
            minWidth = 0; minHeight = 0
            minimumWidth = 0; minimumHeight = 0
            setPadding(0, 0, 0, 0); includeFontPadding = false
            setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END
            background = RippleDrawable(ColorStateList.valueOf(colors.ripple), shape(Color.parseColor("#1E2733"), 4), shape(Color.WHITE, 4))
            keys.add(this)
        }
        fun keyRow(vararg buttons: TextView) {
            val row = row()
            buttons.forEach { button ->
                // Horizontal weights own width; MATCH_PARENT height avoids zero-height keys.
                row.addView(button, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(1), dp(1), dp(1), dp(1)) })
            }
            content.addView(row, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        var lastTextSize = Float.NaN
        pad.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val density = context.resources.displayMetrics.density
            val size = RepeaterPadMath.textSize(pad.width / density, pad.height / density)
            if (lastTextSize != size) { lastTextSize = size; keys.forEach { it.textSize = size } }
        }
        fun drag(view: View, resize: Boolean) {
            var startX = 0f; var startY = 0f; var width = 0; var height = 0; var left = 0f; var top = 0f
            view.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        startX = event.rawX; startY = event.rawY
                        width = (pad.width / context.resources.displayMetrics.density).toInt()
                        height = (pad.height / context.resources.displayMetrics.density).toInt()
                        left = pad.x; top = pad.y; view.parent.requestDisallowInterceptTouchEvent(true); true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val host = pad.parent as? View ?: return@setOnTouchListener false
                        val dx = event.rawX - startX; val dy = event.rawY - startY
                        if (resize) {
                            geometry.widthDp = (width + dx / context.resources.displayMetrics.density).toInt().coerceIn(240, 1200)
                            geometry.heightDp = (height + dy / context.resources.displayMetrics.density).toInt().coerceIn(144, 640)
                        } else {
                            geometry.x = if (host.width > pad.width) ((left + dx) / (host.width - pad.width)).coerceIn(0f, 1f) else 0f
                            geometry.y = if (host.height > pad.height) ((top + dy) / (host.height - pad.height)).coerceIn(0f, 1f) else 0f
                        }
                        changed(); true
                    }
                    android.view.MotionEvent.ACTION_UP -> { view.parent.requestDisallowInterceptTouchEvent(false); view.performClick(); true }
                    android.view.MotionEvent.ACTION_CANCEL -> { view.parent.requestDisallowInterceptTouchEvent(false); true }
                    else -> false
                }
            }
        }
        val handle = keyButton("⋮⋮ Drag") {}.apply { contentDescription = "Drag floating HTTP keyboard. Use scale buttons to resize accessibly." }
        val resize = keyButton("↘ Resize") {}.apply { contentDescription = "Drag to resize floating HTTP keyboard" }
        drag(handle, false); drag(resize, true)
        keyRow(handle, resize, keyButton("Hide") { key("Hide") })
        fun scale(label: String, w: Int, h: Int) = keyButton(label) {
            geometry.widthDp = (geometry.widthDp + w).coerceIn(240, 1200)
            geometry.heightDp = (geometry.heightDp + h).coerceIn(144, 640); changed()
        }
        keyRow(scale("Width −", -48, 0), scale("Width +", 48, 0), scale("Height −", 0, -48), scale("Height +", 0, 48))
        var shifted = false
        val letters = mutableListOf<TextView>()
        for (rowKeys in listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm", "/:?&={}[]\"'\\-_")) {
            val row = rowKeys.map { c -> keyButton(c.toString()) { key(if (shifted && c.isLetter()) c.uppercase() else c.toString()) }.also { if (c.isLetter()) letters.add(it) } }
            keyRow(*row.toTypedArray())
        }
        keyRow(keyButton("Shift") {
            shifted = !shifted; letters.forEach { it.text = if (shifted) it.text.toString().uppercase() else it.text.toString().lowercase() }
        }, *arrayOf("Space", "Tab", "Enter", "Backspace", "Paste", "Clear").map { label -> keyButton(if (label == "Backspace") "⌫" else label) { key(label) }.apply { contentDescription = label } }.toTypedArray())
        return pad
    }
    // End Repeater-only solid chrome/input pad.

    fun panel() = column().apply {
        background = glass()
        val pad = dim("panel_padding")
        setPadding(pad, pad, pad, pad)
        elevation = dim("shadow").toFloat()
    }

    fun heading(title: String, description: String? = null) = column().apply {
        addView(text(title, bold = true).apply { typography(this, "title"); isAccessibilityHeading = true })
        if (description != null) addView(text(description, color = colors.secondary), line(4))
    }

    fun section(title: String, description: String) = panel().apply {
        addView(text(title, color = colors.foreground, bold = true).apply { typography(this, "section"); isAccessibilityHeading = true })
        addView(text(description, color = colors.secondary), line(8))
    }

    fun badge(value: String, color: Int = colors.accent) = text(value, 12, color, true).apply {
        setPadding(dp(9), dp(5), dp(9), dp(5))
        background = shape(colors.selected, 10)
    }

    fun button(value: String, primary: Boolean = false, danger: Boolean = false, click: () -> Unit) = text(value, 14,
        colors.foreground, true).apply {
        gravity = Gravity.CENTER
        minHeight = dim("touch_target")
        setPadding(dp(12), dp(10), dp(12), dp(10))
        styleButton(this, primary, danger)
        elevation = dim("shadow").toFloat()
        isFocusable = true
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Button"
            }
        }
        setOnClickListener { click() }
        LiquidMotion.press(this)
    }

    fun styleButton(view: TextView, primary: Boolean = false, danger: Boolean = false) {
        val foreground = when { danger -> colors.error; primary -> colors.onAccent; else -> colors.foreground }
        view.setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(colors.muted, foreground)))
        view.background = buttonBackground(primary = primary, danger = danger)
    }

    fun buttonBackground(primary: Boolean = false, selected: Boolean = false, danger: Boolean = false): Drawable {
        val key = (if (primary) 1 else 0) or (if (selected) 2 else 0) or (if (danger) 4 else 0)
        buttonMaterials[key]?.let { return it.newDrawable(context.resources).mutate() }
        val radius = dim("button_radius").toFloat()
        val states = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), material(radius, enabled = false))
            addState(intArrayOf(), material(radius, primary || selected, danger))
        }
        val mask = GradientDrawable().apply { setColor(this@LiquidUi.colors.highlight); cornerRadius = radius }
        // Dark feedback preserves muted-red enabled text contrast instead of washing it out.
        val ripple = if (danger) Color.parseColor("#30000000") else colors.ripple
        val background = RippleDrawable(ColorStateList.valueOf(ripple), states, mask)
        background.constantState?.let { buttonMaterials[key] = it }
        return background.mutate()
    }

    fun icon(view: TextView, name: String, tint: Int = colors.accent) {
        val drawable = context.getDrawable(context.resources.getIdentifier("ic_liquid_$name", "drawable", context.packageName))!!.mutate()
        drawable.setTint(tint)
        val size = if (name == "play" || name == "pause") dp(24) else dim("icon")
        drawable.setBounds(0, 0, size, size)
        view.setCompoundDrawablesRelative(drawable, null, null, null)
        view.compoundDrawablePadding = dp(8)
    }

    fun editor(view: EditText) {
        view.setTextColor(colors.foreground)
        view.setHintTextColor(colors.muted)
        typography(view, "editor")
        view.typeface = Typeface.MONOSPACE
        view.gravity = Gravity.TOP or Gravity.START
        view.setHorizontallyScrolling(true)
        view.isHorizontalScrollBarEnabled = true
        view.setPadding(dp(14), dp(14), dp(14), dp(14))
        view.background = shape(colors.editor, border = colors.stroke).apply { cornerRadius = dim("input_radius").toFloat() }
        view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        view.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        view.isSaveEnabled = false
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val scrollable = v.canScrollVertically(1) || v.canScrollVertically(-1) ||
                        v.canScrollHorizontally(1) || v.canScrollHorizontally(-1)
                    v.parent?.requestDisallowInterceptTouchEvent(scrollable)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false // Preserve native selection, cursor, scrolling, focus and keyboard actions.
        }
    }

    val methodStripColor = 0xFF1E242D.toInt()

    /** Method badges only: opaque flat fill, neutral border, no material or method tint. */
    fun methodPillBackground() = GradientDrawable().apply {
        setColor(0xFF1E242D.toInt())
        cornerRadius = dp(10).toFloat()
        setStroke(dp(1), 0xFF2D3542.toInt())
    }

    /** History header/status only: mask the underlying glass without changing padding or ink. */
    fun historyHeaderBackground() = GradientDrawable().apply {
        setColor(0xFF1E242D.toInt())
        cornerRadius = dp(10).toFloat()
        setStroke(dp(1), 0xFF2D3542.toInt())
    }

    fun methodColor(method: String) = Color.parseColor(dev.t4xsuite.proxy.HttpMessageEditor.methodColorHex(method))

    fun statusColor(status: Int) = dev.t4xsuite.proxy.HttpMessageEditor.statusColorHex(status)?.let(Color::parseColor)
        ?: when (status) { in 300..399 -> colors.gold; in 100..199 -> colors.cyan; else -> colors.secondary }

    /** Isolated Repeater controls: no changes to shared dock/buttons/editor. */
    fun repeaterSwitcher() = row().apply {
        setPadding(dp(4), dp(4), dp(4), dp(4))
        background = shape(colors.background, 30, colors.stroke)
        elevation = dp(8).toFloat()
    }

    fun repeaterToggle(label: String, iconName: String, click: () -> Unit) = text(label, 14, colors.secondary, true).apply {
        gravity = Gravity.CENTER
        minHeight = dim("touch_target")
        setPadding(dp(8), dp(6), dp(8), dp(6))
        val image = context.getDrawable(context.resources.getIdentifier(iconName, "drawable", context.packageName))!!.mutate()
        image.setBounds(0, 0, dp(20), dp(18))
        setCompoundDrawablesRelative(image, null, null, null)
        compoundDrawablePadding = dp(6)
        isFocusable = true
        contentDescription = "$label panel"
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Button"
            }
        }
        setOnClickListener { click() }
    }

    fun selectRepeaterToggle(view: TextView, selected: Boolean) {
        view.isSelected = selected
        val ink = if (selected) colors.accent else colors.secondary
        view.setTextColor(ink)
        view.compoundDrawablesRelative[0]?.setTint(ink)
        view.background = RippleDrawable(ColorStateList.valueOf(colors.ripple), shape(if (selected) colors.selected else Color.TRANSPARENT, 26), shape(Color.WHITE, 26))
        if (Build.VERSION.SDK_INT >= 30) view.stateDescription = if (selected) "Selected" else "Not selected"
    }

    /** Response-only inline segments: 28dp visuals inside 48dp accessible bounds. */
    fun responseModeTab(label: String, click: () -> Unit) = text(label, 12, colors.secondary, true).apply {
        gravity = Gravity.CENTER
        minWidth = dp(48)
        minHeight = dp(48)
        setPadding(dp(6), 0, dp(6), 0)
        setSingleLine(true)
        isFocusable = true
        contentDescription = "$label response view"
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Button"
            }
        }
        setOnClickListener { click() }
    }

    fun selectResponseModeTab(view: TextView, selected: Boolean) {
        view.isSelected = selected
        view.setTextColor(if (selected) colors.accent else colors.secondary)
        val segment = shape(if (selected) colors.selected else Color.TRANSPARENT, 4)
        view.background = InsetDrawable(RippleDrawable(ColorStateList.valueOf(colors.ripple), segment, shape(Color.WHITE, 4)),
            0, dp(10), 0, dp(10))
        if (Build.VERSION.SDK_INT >= 30) view.stateDescription = if (selected) "Selected" else "Not selected"
    }

    /** Native, bounded checkerboard; never loads an external image/resource. */
    fun responseCheckerboard(): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val box = RectF(bounds)
            val path = android.graphics.Path().apply { addRoundRect(box, dp(12).toFloat(), dp(12).toFloat(), android.graphics.Path.Direction.CW) }
            val save = canvas.save()
            canvas.clipPath(path)
            paint.color = colors.editor
            canvas.drawRect(box, paint)
            paint.color = colors.panel
            val tile = dp(12).coerceAtLeast(1)
            for (y in bounds.top until bounds.bottom step tile) {
                for (x in bounds.left until bounds.right step tile) {
                    if (((x - bounds.left) / tile + (y - bounds.top) / tile) % 2 == 0)
                        canvas.drawRect(x.toFloat(), y.toFloat(), (x + tile).toFloat(), (y + tile).toFloat(), paint)
                }
            }
            canvas.restoreToCount(save)
            paint.color = colors.stroke
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1).toFloat()
            box.inset(.5f, .5f)
            canvas.drawRoundRect(box, dp(12).toFloat(), dp(12).toFloat(), paint)
            paint.style = Paint.Style.FILL
        }
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Suppress("DEPRECATION")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private class HttpInk(color: Int) : ForegroundColorSpan(color)
    private class HttpBold : StyleSpan(Typeface.BOLD)

    /** Owned, bounded, presentation-only spans. Never replace characters or move selection. */
    fun highlightHttp(target: Spannable) {
        target.getSpans(0, target.length, HttpInk::class.java).forEach { target.removeSpan(it) }
        target.getSpans(0, target.length, HttpBold::class.java).forEach { target.removeSpan(it) }
        val raw = target.subSequence(0, minOf(target.length, 128 * 1024)).toString()
        var budget = 5000
        fun ink(start: Int, end: Int, color: Int, bold: Boolean = false) {
            if (start < 0 || end <= start || end > raw.length || budget-- <= 0) return
            target.setSpan(HttpInk(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (bold) target.setSpan(HttpBold(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        var offset = 0
        var bodyStart = raw.length
        while (offset < raw.length) {
            val firstEnd = raw.indexOf('\n', offset).let { if (it < 0) raw.length else it }
            val first = raw.substring(offset, firstEnd).trimEnd('\r')
            var interim = false
            if (first.startsWith("HTTP/")) {
                val status = Regex("HTTP/1\\.[01] ([1-5][0-9]{2})(?: .*|$)").matchEntire(first)
                if (status != null) {
                    val code = status.groupValues[1].toInt()
                    val color = statusColor(code)
                    ink(offset + first.indexOf(' ') + 1, offset + first.length, color, true)
                    interim = code in 100..199 && code != 101
                }
            } else {
                val request = Regex("([!#$%&'*+.^_`|~0-9A-Za-z-]+) (\\S+) HTTP/(?:1\\.1|2(?:\\.0)?)").matchEntire(first)
                if (request != null) {
                    val method = request.groups[1]!!
                    ink(offset + method.range.first, offset + method.range.last + 1, methodColor(method.value), true)
                    val path = request.groups[2]!!
                    val start = offset + path.range.first
                    ink(start, offset + path.range.last + 1, colors.cyan)
                    val query = path.value.indexOf('?')
                    if (query >= 0) Regex("(?:[?&])([^=&]+)=?").findAll(path.value.substring(query)).forEach {
                        val key = it.groups[1]!!
                        ink(start + query + key.range.first, start + query + key.range.last + 1, colors.gold)
                    }
                } else return
            }
            var cursor = firstEnd + 1
            while (cursor < raw.length) {
                val end = raw.indexOf('\n', cursor).let { if (it < 0) raw.length else it }
                val line = raw.substring(cursor, end).trimEnd('\r')
                if (line.isEmpty()) { bodyStart = end + 1; break }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    ink(cursor, cursor + colon + 1, if (line.startsWith("Host:", true)) colors.cyan else colors.gold)
                    ink(cursor + colon + 1, cursor + line.length, colors.foreground)
                }
                cursor = end + 1
            }
            if (!interim || bodyStart >= raw.length) break
            offset = bodyStart
        }
        if (bodyStart >= raw.length) return
        val body = raw.substring(bodyStart)
        val literal = Regex("(?:-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?|true|false|null)(?![\\w])")
        var index = 0
        while (index < body.length && budget > 0) {
            val start = index
            var end: Int
            val c = body[index]
            when {
                c == '"' -> {
                    index++
                    var closed = false
                    while (index < body.length) {
                        val next = body[index++]
                        if (next == '\\' && index < body.length) index++
                        else if (next == '"') { closed = true; break }
                    }
                    if (!closed) break
                    end = index
                }
                c == '<' && (body.getOrNull(index + 1)?.isLetter() == true || body.getOrNull(index + 1) == '/') -> {
                    val close = body.indexOf('>', index + 1)
                    if (close < 0) break
                    end = close + 1
                }
                (c.isDigit() || c in "-tfn") && (index == 0 || !body[index - 1].isLetterOrDigit() && body[index - 1] != '_') -> {
                    val token = literal.matchAt(body, index)
                    if (token == null) { index++; continue }
                    end = token.range.last + 1
                }
                else -> { index++; continue }
            }
            index = end
            var next = end
            while (next < body.length && body[next].isWhitespace()) next++
            val color = when {
                c == '<' -> colors.cyan
                c == '"' && body.getOrNull(next) == ':' -> colors.cyan
                c == '"' -> colors.success
                c in "tfn" -> colors.gold
                else -> colors.accent
            }
            ink(bodyStart + start, bodyStart + end, color)
        }
    }
}

/** Finite, decorative animations only. All traffic actions remain synchronous callbacks. */
// Pure Repeater geometry: independent overlay bounds and proportional key typography.
internal object RepeaterPadMath {
    data class Bounds(val x: Int, val y: Int, val width: Int, val height: Int)
    fun fit(hostWidth: Int, hostHeight: Int, width: Int, height: Int, x: Float, y: Float): Bounds {
        val w = hostWidth.coerceAtLeast(0); val h = hostHeight.coerceAtLeast(0)
        val pw = width.coerceIn(0, w); val ph = height.coerceIn(0, h)
        val px = ((w - pw) * (if (x.isFinite()) x else .5f).coerceIn(0f, 1f)).toInt()
        val py = ((h - ph) * (if (y.isFinite()) y else 1f).coerceIn(0f, 1f)).toInt()
        return Bounds(px, py, pw, ph)
    }
    fun textSize(widthDp: Float, heightDp: Float): Float =
        maxOf(9f, minOf(14f, 14f * minOf(widthDp.coerceAtLeast(0f) / 540f, heightDp.coerceAtLeast(0f) / 280f)))
}
// End pure Repeater geometry.

internal object LiquidMotion {
    const val PRESS = 140L
    const val TAB = 240L
    const val CARD = 200L
    const val STATUS = 280L

    fun enabled(view: View) = ValueAnimator.areAnimatorsEnabled() &&
        Settings.Global.getFloat(view.context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f

    private fun cleanup(view: View) {
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                v.animate().cancel()
                v.alpha = 1f; v.translationY = 0f; v.scaleX = 1f; v.scaleY = 1f
            }
        })
    }

    fun press(view: View) {
        cleanup(view)
        view.setOnTouchListener { v, event ->
            val scale = when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> .98f
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 1f
                else -> null
            }
            if (scale != null) {
                if (enabled(v) && v.isEnabled)
                    v.animate().scaleX(scale).scaleY(scale).setDuration(PRESS).start()
                else { v.animate().cancel(); v.scaleX = 1f; v.scaleY = 1f }
            }
            false
        }
    }

    fun enter(view: View, duration: Long = CARD) {
        view.animate().cancel()
        if (!enabled(view) || !view.isAttachedToWindow) return
        view.alpha = .65f
        view.translationY = 5f * view.resources.displayMetrics.density
        view.animate().alpha(1f).translationY(0f).setInterpolator(DecelerateInterpolator()).setDuration(duration).start()
    }

    fun watch(view: View) = cleanup(view)

    fun expand(view: View, show: Boolean) {
        view.animate().cancel()
        view.visibility = if (show) View.VISIBLE else View.GONE
        view.alpha = 1f
        if (show) enter(view)
    }
}
