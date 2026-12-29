package dev.t4xsuite.ai

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.style.StyleSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import dev.t4xsuite.ui.ProxyActivity
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** Retained conversation data contains no Activity or Android View references. */
class AiSessionState {
    val messages: MutableList<AiMessage> = mutableListOf()
    var usage: AiUsage = AiUsage()
    var inputDraft: String = ""
    var visible: Boolean = false
    var activeContext: String = ""
    var streaming: Boolean = false
    var activeAssistant: String = ""
    var status: String = ""
    var lastError: String = ""
    var lastStreamRenderMs: Long = 0L
}

/** Native, Activity-hosted AI window. The worker and running client survive Activity rotation. */
class AiWindowController(
    activity: ProxyActivity,
    private val root: FrameLayout,
    private val bridge: AiAppDataBridge,
    val state: AiSessionState,
) {
    private var activityRef = WeakReference(activity)
    private var overlay: FrameLayout? = null
    private var safeArea: FrameLayout? = null
    private var card: LinearLayout? = null
    private var chat: LinearLayout? = null
    private var chatScroll: ScrollView? = null
    private var composer: EditText? = null
    private var send: FrameLayout? = null
    private var sendIcon: ImageView? = null
    private var contextHud: TextView? = null
    private var progress: ProgressBar? = null
    private var mentionList: LinearLayout? = null
    private var contextChip: LinearLayout? = null
    private var contextLabel: TextView? = null
    private var contextStatus: TextView? = null
    private var statusView: TextView? = null
    private var config: AiVaultConfig = loadConfig()
    private val dialogs = linkedSetOf<AlertDialog>()
    private var modelPickerDialog: AlertDialog? = null
    private var mentionPopup: PopupWindow? = null
    private var sessionMenuPopup: PopupWindow? = null
    private var detached = false

    init {
        detached = false
        currentController.set(WeakReference(this))
        if (state.visible) showWindow()
        else refreshComposerState()
    }

    fun open(context: String) {
        if (detached) return
        state.visible = true
        state.lastError = ""
        state.activeContext = if (context in setOf("repeater", "history", "proxy")) "@$context" else ""
        showWindow()
    }

    fun handleBack(): Boolean {
        if (!state.visible) return false
        hideWindow()
        return true
    }

    /** Release all Activity-owned UI. A live model request is intentionally not cancelled. */
    fun detachUi() {
        detached = true
        if (currentController.get()?.get() === this) currentController.set(null)
        uiHandler.removeCallbacks(streamRefresh)
        dialogs.toList().forEach { runCatching { it.dismiss() } }
        dialogs.clear()
        modelPickerDialog?.let { runCatching { it.dismiss() } }
        modelPickerDialog = null
        sessionMenuPopup?.let { runCatching { it.dismiss() } }
        sessionMenuPopup = null
        mentionPopup?.dismiss()
        mentionPopup = null
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        overlay = null
        safeArea = null
        card = null
        chat = null
        chatScroll = null
        composer = null
        send = null
        sendIcon = null
        contextHud = null
        progress = null
        mentionList = null
        contextChip = null
        contextLabel = null
        contextStatus = null
        statusView = null
        activityRef.clear()
    }

    private fun showWindow() {
        val activity = activityRef.get() ?: return
        if (detached || activity.isFinishing || activity.isDestroyed) return
        state.visible = true
        if (overlay?.parent !== root) buildWindow(activity)
        overlay?.visibility = View.VISIBLE
        renderMessages()
        refreshComposerState()
        composer?.post {
            if (state.visible && state.inputDraft.isNotBlank() && state.messages.isEmpty()) {
                composer?.requestFocus()
                composer?.setSelection(composer?.text?.length ?: 0)
            }
        }
    }

    private fun hideWindow() {
        state.inputDraft = composer?.text?.toString() ?: state.inputDraft
        state.visible = false
        sessionMenuPopup?.dismiss()
        modelPickerDialog?.dismiss()
        overlay?.visibility = View.GONE
        hideKeyboard()
    }

    private fun buildWindow(activity: ProxyActivity) {
        val host = FrameLayout(activity).apply { isFocusable = true; isFocusableInTouchMode = true }
        val scrim = View(activity).apply {
            setBackgroundColor(0x99000000.toInt())
            isClickable = true
            contentDescription = "Dismiss AI Assistant"
            setOnClickListener { hideWindow() }
        }
        host.addView(scrim, FrameLayout.LayoutParams(MATCH, MATCH))
        val safe = FrameLayout(activity)
        host.addView(safe, FrameLayout.LayoutParams(MATCH, MATCH))
        val windowCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            background = surface(activity, 0xFF0F141D.toInt(), 16, 0xFF232B38.toInt())
            elevation = dp(activity, 10).toFloat()
            isClickable = true
            isFocusable = true
        }
        safe.addView(windowCard, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        overlay = host
        safeArea = safe
        card = windowCard
        buildHeader(activity, windowCard)
        buildHud(activity, windowCard)
        val feed = ScrollView(activity).apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(0, dp(activity, 8), 0, dp(activity, 8))
        }
        val feedItems = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        feed.addView(feedItems, FrameLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        windowCard.addView(feed, LinearLayout.LayoutParams(MATCH, 0, 1f))
        chatScroll = feed
        chat = feedItems
        val mentionBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = surface(activity, 0xFF080A0E.toInt(), 10, 0xFF232B38.toInt())
            setPadding(dp(activity, 5), dp(activity, 4), dp(activity, 5), dp(activity, 4))
        }
        mentionList = mentionBox
        windowCard.addView(mentionBox, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(activity, 6)
        })
        statusView = label(activity, "", 11, MUTED).apply {
            visibility = View.GONE
            setPadding(dp(activity, 8), dp(activity, 4), dp(activity, 8), dp(activity, 4))
            background = surface(activity, 0xFF171D27.toInt(), 8, 0xFF27303D.toInt())
        }
        windowCard.addView(statusView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(activity, 6)
        })
        buildAttachedContext(activity, windowCard)
        val inputRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        val input = EditText(activity).apply {
            setTextColor(FOREGROUND); setHintTextColor(MUTED)
            hint = "Ask AI Assistant..."
            textSize = 14f
            minLines = 1; maxLines = 4; setSingleLine(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            minHeight = dp(activity, 48)
            setPadding(dp(activity, 16), dp(activity, 12), dp(activity, 16), dp(activity, 12))
            background = surface(activity, 0xFF0B0F16.toInt(), 24, 0xFF232B38.toInt())
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setText(state.inputDraft)
            filters = arrayOf(android.text.InputFilter.LengthFilter(16_000))
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEND) { handleSend(); true } else false
            }
            var isUpdatingMentionSpans = false
            val mentionSpans = mutableListOf<Any>()
            val mentionPattern = Regex("""(?i)(?<!\S)@(?:history(?:#[0-9]+)?|repeater(?:#[1-8])?|proxy)(?![A-Za-z0-9_.#-])""")
            fun highlightMentions(editable: Editable) {
                if (isUpdatingMentionSpans) return
                isUpdatingMentionSpans = true
                try {
                    // Only remove our own spans: preserve selection, composing and pasted styles.
                    mentionSpans.forEach { editable.removeSpan(it) }
                    mentionSpans.clear()
                    mentionPattern.findAll(editable).forEach { match ->
                        val color = ForegroundColorSpan(0xFFD6B56D.toInt())
                        val bold = StyleSpan(Typeface.BOLD)
                        for (span in listOf(color, bold)) {
                            mentionSpans += span
                            editable.setSpan(span, match.range.first, match.range.last + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                } finally {
                    isUpdatingMentionSpans = false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (isUpdatingMentionSpans) return
                    state.inputDraft = s?.toString().orEmpty()
                    s?.let { highlightMentions(it) }
                    updateMentionSuggestions()
                    updateHud()
                }
            })
            highlightMentions(text)
        }
        composer = input
        inputRow.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val action = FrameLayout(activity).apply {
            isClickable = true; isFocusable = true
            minimumWidth = dp(activity, 48); minimumHeight = dp(activity, 48)
            setOnClickListener { handleSend() }
            contentDescription = "Send prompt"
        }
        val sendSurface = FrameLayout(activity).apply { background = circle(activity, GOLD, GOLD) }
        sendIcon = icon(activity, "ic_liquid_send", 0xFF080A0E.toInt())
        sendSurface.addView(sendIcon, FrameLayout.LayoutParams(dp(activity, 18), dp(activity, 18), Gravity.CENTER))
        action.addView(sendSurface, FrameLayout.LayoutParams(dp(activity, 44), dp(activity, 44), Gravity.CENTER))
        send = action
        inputRow.addView(action, LinearLayout.LayoutParams(dp(activity, 48), dp(activity, 48)).apply {
            marginStart = dp(activity, 7)
        })
        windowCard.addView(inputRow, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        safe.setOnApplyWindowInsetsListener { view, insets ->
            val bars = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()) else null
            val imeBottom = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
            val bottom = maxOf(bars?.bottom ?: 0, imeBottom)
            view.setPadding(bars?.left ?: 0, bars?.top ?: 0, bars?.right ?: 0, bottom)
            view.post { resizeCard() }
            insets
        }
        safe.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> resizeCard() }
        host.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> resizeCard() }
        root.addView(host, FrameLayout.LayoutParams(MATCH, MATCH))
        host.requestApplyInsets()
        resizeCard()
        renderMessages()
        refreshComposerState()
    }

    private fun buildHeader(activity: ProxyActivity, parent: LinearLayout) {
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(aiEmblem(activity, 36, 18), LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36)).apply {
            marginEnd = dp(activity, 8)
        })
        val titles = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
        titles.addView(label(activity, "AI Assistant", 15, FOREGROUND).apply {
            typeface = Typeface.DEFAULT_BOLD
            setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val active = label(activity, selectorText(), 12, 0xFFC5D0DC.toInt()).apply {
            setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(activity, 4), 0, dp(activity, 4))
            isClickable = true; isFocusable = true
            setOnClickListener { showModelPicker() }
            contentDescription = "Select AI profile and model"
        }
        titles.addView(active, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(headerAction(activity, "+", "New, clear or compact session") { showChatMenu(it) })
        row.addView(headerAction(activity, "⚙", "AI settings") { showSettings() })
        row.addView(headerAction(activity, "×", "Close AI Assistant") { hideWindow() })
        parent.addView(row, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun buildHud(activity: ProxyActivity, parent: LinearLayout) {
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val meter = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        contextHud = label(activity, "Context 0% · In 0 · Out 0", 11, MUTED).apply {
            typeface = Typeface.MONOSPACE; setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END
        }
        meter.addView(contextHud)
        progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressDrawable = LayerDrawable(arrayOf(
                surface(activity, 0xFF1E242D.toInt(), 2, 0xFF1E242D.toInt()),
                ClipDrawable(surface(activity, GOLD, 2, GOLD), Gravity.LEFT, ClipDrawable.HORIZONTAL)
            )).apply { setId(0, android.R.id.background); setId(1, android.R.id.progress) }
            progressTintList = ColorStateList.valueOf(GOLD)
            progressBackgroundTintList = ColorStateList.valueOf(0xFF1E242D.toInt())
        }
        meter.addView(progress, LinearLayout.LayoutParams(MATCH, dp(activity, 3)).apply { topMargin = dp(activity, 6) })
        row.addView(meter, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val maskTarget = FrameLayout(activity).apply {
            minimumHeight = dp(activity, 48); isClickable = true; isFocusable = true
        }
        val mask = LinearLayout(activity).apply {
            gravity = Gravity.CENTER; setPadding(dp(activity, 9), 0, dp(activity, 9), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val lock = icon(activity, "ic_liquid_lock", GOLD)
        mask.addView(lock, LinearLayout.LayoutParams(dp(activity, 12), dp(activity, 12)).apply { marginEnd = dp(activity, 5) })
        val maskText = label(activity, "", 11, GOLD)
        mask.addView(maskText)
        fun styleMask() {
            val on = config.redactSecrets
            val ink = if (on) 0xFF76C182.toInt() else 0xFFCC5652.toInt()
            maskText.text = "Mask Auth · ${if (on) "ON" else "OFF"}"
            maskText.setTextColor(ink); lock.imageTintList = ColorStateList.valueOf(ink)
            mask.background = surface(activity, if (on) 0xFF13261C.toInt() else 0xFF2B1719.toInt(), 16,
                if (on) 0xFF3D7A56.toInt() else 0xFF7A3D42.toInt())
            maskTarget.contentDescription = "${maskText.text}. Toggle authorization header masking"
            maskTarget.isSelected = on
        }
        styleMask()
        maskTarget.setOnClickListener {
            config = config.copy(redactSecrets = !config.redactSecrets)
            persistConfig(); styleMask(); updateHud()
        }
        maskTarget.addView(mask, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 32), Gravity.CENTER))
        row.addView(maskTarget, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 48)).apply { marginStart = dp(activity, 8) })
        parent.addView(row, LinearLayout.LayoutParams(MATCH, dp(activity, 48)))
        updateHud()
    }

    private fun resizeCard() {
        val safe = safeArea ?: return
        val panel = card ?: return
        val width = (safe.width - safe.paddingLeft - safe.paddingRight).takeIf { it > 0 } ?: return
        val height = (safe.height - safe.paddingTop - safe.paddingBottom).takeIf { it > 0 } ?: return
        val lp = panel.layoutParams as? FrameLayout.LayoutParams ?: return
        lp.width = (width * .90f).toInt().coerceAtLeast(dp(activityRef.get(), 260))
        lp.height = (height * .85f).toInt().coerceAtLeast(dp(activityRef.get(), 300)).coerceAtMost(height)
        lp.gravity = Gravity.CENTER
        panel.layoutParams = lp
    }

    private fun handleSend() {
        val activity = activityRef.get() ?: return
        if (state.streaming) { activeClient.get()?.cancel(); return }
        var prompt = composer?.text?.toString().orEmpty().trim()
        if (prompt.isBlank()) return
        val context = state.activeContext
        if (context.isNotBlank() && AiContextBuilder.parseMentions(prompt).none { "@${it.kind}" == context }) prompt = "$context $prompt"
        state.messages += AiMessage(System.currentTimeMillis(), "user", prompt, timestampMs = System.currentTimeMillis())
        state.inputDraft = ""
        state.lastError = ""
        composer?.setText("")
        setStreaming(true)
        renderMessages()
        val selection = config.activeSelection
        val profile = config.profiles.firstOrNull { it.id == selection?.profileId }
        val model = profile?.models?.firstOrNull { it.id == selection?.modelId }
        if (profile == null || model == null || profile.apiKey.isBlank()) {
            setStreaming(false)
            state.lastError = "Add an API key and select a model in Settings."
            state.messages += AiMessage(System.currentTimeMillis(), "assistant", state.lastError)
            renderMessages(); return
        }
        state.activeAssistant = ""
        val history = synchronized(state.messages) { state.messages.toList() }
        val appMd = runCatching { vault(activity).loadBundledAppMd() }.getOrDefault("")
        val agentMd = runCatching { vault(activity).loadAgentMd() }.getOrDefault("")
        val flags = config
        try {
            worker.execute {
                val client = AiClient(profile, model.id, bridge, appMd, agentMd,
                    redactSecrets = flags.redactSecrets,
                    stripNoiseHeaders = flags.stripNoiseHeaders,
                    smartJunkFilter = flags.smartJunkFilter)
                activeClient.set(client)
                try {
                    val result = client.run(history, onText = { delta -> appendStream(delta) }, onToolActivity = { _, summary ->
                        synchronized(state) { state.status = summary }
                        publish()
                    })
                    synchronized(state) {
                        state.messages.clear()
                        state.messages.addAll(result.messages.takeLast(MAX_MESSAGES))
                        state.usage = result.usage
                        state.status = ""
                        state.activeAssistant = ""
                        state.lastError = ""
                    }
                } catch (_: java.util.concurrent.CancellationException) {
                    synchronized(state) { state.status = "Stopped"; state.activeAssistant = "" }
                } catch (error: Throwable) {
                    val safe = (error.message ?: "AI request failed").take(300)
                    synchronized(state) {
                        state.lastError = "Error: $safe"
                        state.status = ""
                        state.activeAssistant = ""
                    }
                } finally {
                    activeClient.compareAndSet(client, null)
                    synchronized(state) { state.streaming = false }
                    flushStreamNow()
                    publish()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            setStreaming(false)
            state.messages += AiMessage(System.currentTimeMillis(), "assistant", "AI worker is busy.")
            renderMessages()
        }
        refreshComposerState()
    }

    private fun appendStream(delta: String) {
        synchronized(state) {
            state.activeAssistant += delta
            val elapsed = SystemClock.uptimeMillis() - state.lastStreamRenderMs
            if (elapsed >= STREAM_INTERVAL_MS) {
                state.lastStreamRenderMs = SystemClock.uptimeMillis()
                uiHandler.removeCallbacks(streamRefresh)
                uiHandler.post(streamRefresh)
            } else if (!uiHandler.hasCallbacksCompat(streamRefresh)) {
                uiHandler.postDelayed(streamRefresh, STREAM_INTERVAL_MS - elapsed)
            }
        }
    }

    private fun flushStreamNow() {
        uiHandler.removeCallbacks(streamRefresh)
        uiHandler.post(streamRefresh)
    }

    private fun flushStream() {
        state.lastStreamRenderMs = SystemClock.uptimeMillis()
        if (!state.visible || detached) return
        renderMessages()
    }

    private fun setStreaming(value: Boolean) {
        synchronized(state) { state.streaming = value; state.status = if (value) "Thinking…" else "" }
        refreshComposerState()
    }

    private fun refreshComposerState() {
        val button = send ?: return
        val activity = activityRef.get() ?: return
        val streaming = synchronized(state) { state.streaming }
        button.contentDescription = if (streaming) "Stop AI response" else "Send prompt"
        val fill = if (streaming) 0xFFCC5652.toInt() else GOLD
        button.getChildAt(0).background = circle(activity, fill, fill)
        sendIcon?.apply {
            if (streaming) {
                // A drawable rectangle, not a font glyph: a crisp stop square on every device.
                setImageDrawable(GradientDrawable().apply { setColor(0xFFFFFFFF.toInt()) })
            } else setImageResource(activity.resources.getIdentifier("ic_liquid_send", "drawable", activity.packageName))
            imageTintList = ColorStateList.valueOf(if (streaming) 0xFFFFFFFF.toInt() else 0xFF080A0E.toInt())
            val size = dp(activity, if (streaming) 12 else 18)
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
        }
        statusView?.apply {
            text = state.status
            visibility = if (state.status.isBlank()) View.GONE else View.VISIBLE
        }
        updateHud()
    }

    private fun renderMessages() {
        val activity = activityRef.get() ?: return
        val target = chat ?: return
        target.removeAllViews()
        val messages = synchronized(state) { state.messages.filter { it.role == "user" || it.role == "assistant" }.takeLast(MAX_MESSAGES) }
        val empty = synchronized(state) { state.messages.isEmpty() && state.activeAssistant.isEmpty() && state.lastError.isBlank() }
        target.gravity = if (empty) Gravity.CENTER else Gravity.TOP
        if (empty) buildEmptyState(activity, target)
        messages.forEach { message -> addBubble(activity, target, message.role, message.content) }
        val partial = synchronized(state) { state.activeAssistant }
        if (partial.isNotEmpty()) addBubble(activity, target, "assistant", partial, streaming = state.streaming)
        state.lastError.takeIf { it.isNotBlank() }?.let { addBubble(activity, target, "assistant", it) }
        chatScroll?.post { chatScroll?.fullScroll(View.FOCUS_DOWN) }
        refreshComposerState()
    }

    private fun buildAttachedContext(activity: ProxyActivity, parent: LinearLayout) {
        val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
        val pill = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = surface(activity, 0xFF1A1915.toInt(), 16, 0xFF8F763C.toInt())
            setPadding(dp(activity, 10), 0, 0, 0)
        }
        contextLabel = label(activity, "", 11, GOLD).apply { typeface = Typeface.DEFAULT_BOLD }
        pill.addView(contextLabel)
        pill.addView(label(activity, "×", 20, GOLD).apply {
            gravity = Gravity.CENTER; isClickable = true; isFocusable = true
            minimumWidth = dp(activity, 48); minimumHeight = dp(activity, 48)
            contentDescription = "Remove attached AI context"
            setOnClickListener { state.activeContext = ""; renderMessages() }
        }, LinearLayout.LayoutParams(dp(activity, 48), dp(activity, 48)))
        row.addView(pill)
        contextStatus = label(activity, "", 11, MUTED).apply { maxLines = 2 }
        row.addView(contextStatus, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(activity, 8) })
        contextChip = row
        parent.addView(row, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(activity, 6) })
    }

    private fun buildEmptyState(activity: ProxyActivity, parent: LinearLayout) {
        val hero = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(0, dp(activity, 16), 0, dp(activity, 16))
        }
        hero.addView(aiEmblem(activity, 52, 24, 1.25f), LinearLayout.LayoutParams(dp(activity, 52), dp(activity, 52)))
        val heading: String
        val subtitle: String
        val prompts: List<String>
        when (state.activeContext) {
            "@repeater" -> {
                heading = "Ask about this request"
                subtitle = "AI reads the attached Repeater request.\nAuth headers stay masked while Mask Auth is ON."
                prompts = listOf("Explain this request", "Find vulnerabilities", "Suggest payloads", "Rewrite this request")
            }
            "@history" -> {
                heading = "Ask about captured traffic"
                subtitle = "AI inspects filtered History exchanges without CONNECT noise.\nAuth headers stay masked while Mask Auth is ON."
                prompts = listOf("Summarize traffic", "Find auth & IDOR", "Spot sensitive data", "Audit API endpoints")
            }
            else -> {
                heading = "Ask AI Assistant"
                subtitle = "Analyze captured HTTP traffic, Repeater requests, or paused flows.\nAuth headers stay masked while Mask Auth is ON."
                prompts = listOf("Summarize traffic", "Find auth & IDOR", "Spot sensitive data", "Audit API endpoints")
            }
        }
        hero.addView(label(activity, heading, 16, FOREGROUND).apply {
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(activity, 14) })
        hero.addView(label(activity, subtitle, 12, MUTED).apply {
            gravity = Gravity.CENTER; setLineSpacing(dp(activity, 3).toFloat(), 1f)
        }, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(activity, 8); bottomMargin = dp(activity, 16)
        })
        prompts.chunked(2).forEach { pair ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            pair.forEachIndexed { index, prompt ->
                val quick = LinearLayout(activity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12))
                    minimumHeight = dp(activity, 64)
                    background = surface(activity, 0xFF141922.toInt(), 10, 0xFF2D3542.toInt())
                    isClickable = true; isFocusable = true; contentDescription = prompt
                    setOnClickListener {
                        if (!state.streaming) {
                            composer?.setText(prompt)
                            handleSend()
                        }
                    }
                }
                quick.addView(icon(activity, "ic_liquid_ai", GOLD), LinearLayout.LayoutParams(dp(activity, 14), dp(activity, 14)).apply { marginEnd = dp(activity, 8) })
                quick.addView(label(activity, prompt, 12, FOREGROUND), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(quick, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = dp(activity, 8)
                })
            }
            hero.addView(row, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(activity, 8) })
        }
        parent.addView(hero, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun addBubble(activity: ProxyActivity, parent: LinearLayout, role: String, content: String, streaming: Boolean = false) {
        val user = role == "user"
        val bubble = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
            background = surface(activity, if (user) 0xFF1B2430.toInt() else 0xFF111821.toInt(), 11,
                if (user) 0xFF344253.toInt() else 0xFF252E3A.toInt())
        }
        bubble.addView(label(activity, if (user) "YOU" else "Ai", 9, if (user) GOLD else MUTED).apply {
            typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, dp(activity, 4))
        })
        if (user) {
            val (prompt, attachments) = userBubbleDisplay(content)
            addMarkdown(activity, bubble, prompt, renderTables = false)
            if (attachments.isNotEmpty()) bubble.addView(label(activity, attachments.joinToString("  ·  "), 10, MUTED).apply {
                setPadding(dp(activity, 7), dp(activity, 4), dp(activity, 7), dp(activity, 4))
                background = surface(activity, 0xFF171D27.toInt(), 6, 0xFF27303D.toInt())
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 5)
            })
        } else addMarkdown(activity, bubble, content, streaming = streaming)
        parent.addView(bubble, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(activity, 5)
            marginStart = if (user) dp(activity, 28) else 0
            marginEnd = if (user) 0 else dp(activity, 18)
        })
    }

    /** Display-only projection: never rewrite the retained/provider message or inspect payload tokens. */
    private fun userBubbleDisplay(content: String): Pair<String, List<String>> {
        val separator = "\n\n[Selected T4xSuite context]\n"
        val contextStart = content.indexOf(separator)
        val prompt = if (contextStart >= 0) content.substring(0, contextStart) else content
        val attachments = AiContextBuilder.parseMentions(prompt)
            .map { it.rawToken.lowercase(java.util.Locale.ROOT) }.distinct()
            .ifEmpty { if (contextStart >= 0) listOf("Context attached") else emptyList() }
        return prompt to attachments
    }

    private fun addMarkdown(activity: ProxyActivity, parent: LinearLayout, content: String, renderTables: Boolean = true, streaming: Boolean = false) {
        // Extract fenced code first; tables never inspect code-card contents.
        fun addProse(text: String, partial: Boolean = false) {
            if (renderTables) addTableText(activity, parent, text, partial)
            else addTextPart(activity, parent, text)
        }
        val regex = Regex("```([^\\n]*)\\n([\\s\\S]*?)```")
        var offset = 0
        regex.findAll(content).forEach { match ->
            if (match.range.first > offset) addProse(content.substring(offset, match.range.first))
            val code = match.groups[2]?.value
            if (code != null) {
                val language = match.groups[1]?.value.orEmpty()
                val block = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(activity, 8), dp(activity, 7), dp(activity, 8), dp(activity, 7))
                    background = surface(activity, 0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
                }
                if (language.isNotBlank()) block.addView(label(activity, language, 9, MUTED))
                val codeText = label(activity, code.trimEnd(), 12, 0xFFD8DEE9.toInt()).apply {
                    typeface = Typeface.MONOSPACE; setTextIsSelectable(true)
                }
                block.addView(codeText)
                val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
                actions.addView(smallAction(activity, "Copy") {
                    val clipboard = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("AI code", code))
                    Toast.makeText(activity, "Copied", Toast.LENGTH_SHORT).show()
                })
                if (HTTP_REQUEST.containsMatchIn(code)) actions.addView(smallAction(activity, "Send to Repeater") {
                    val secure = code.contains("https://", true)
                    setStatus("Drafting to Repeater…")
                    worker.execute {
                        val result = runCatching { bridge.draftToRepeater(code, secure) }.getOrElse { "Draft failed: ${it.message}" }
                        synchronized(state) { state.status = result }
                        publish()
                    }
                })
                block.addView(actions)
                parent.addView(block, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(activity, 5) })
            }
            offset = match.range.last + 1
        }
        if (offset < content.length) addProse(content.substring(offset), streaming)
    }

    private data class MarkdownTable(val startLine: Int, val endLine: Int, val rows: List<List<String>>)

    private fun tableCells(line: String): List<String> = line.trim().removePrefix("|").removeSuffix("|")
        .split('|').map { it.trim() }

    private fun markdownTables(lines: List<String>, streaming: Boolean): List<MarkdownTable> {
        val separator = Regex("""^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)+\|?\s*$""")
        val tables = mutableListOf<MarkdownTable>()
        // A final streaming line may still be a partial separator/value: wait for its newline.
        val completeLines = if (streaming) lines.size - 1 else lines.size
        var index = 0
        var fenced = false
        while (index < completeLines) {
            if (lines[index].trimStart().startsWith("```")) {
                fenced = !fenced
                index++
                continue
            }
            if (!fenced && index + 2 < completeLines && '|' in lines[index] && separator.matches(lines[index + 1])) {
                var end = index + 2
                while (end < completeLines && '|' in lines[end] && !lines[end].trimStart().startsWith("```")) end++
                if (end > index + 2) {
                    val rows = listOf(tableCells(lines[index])) + lines.subList(index + 2, end).map { tableCells(it) }
                    tables += MarkdownTable(index, end, rows)
                    index = end
                    continue
                }
            }
            index++
        }
        return tables
    }

    private fun addTableText(activity: ProxyActivity, parent: LinearLayout, text: String, streaming: Boolean) {
        val lines = text.split('\n')
        var start = 0
        markdownTables(lines, streaming).forEach { table ->
            addTextPart(activity, parent, lines.subList(start, table.startLine).joinToString("\n"))
            addTablePart(activity, parent, table.rows)
            start = table.endLine
        }
        addTextPart(activity, parent, lines.subList(start, lines.size).joinToString("\n"))
    }

    private fun addTablePart(activity: ProxyActivity, parent: LinearLayout, rows: List<List<String>>) {
        val tableCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = surface(activity, 0xFF080A0E.toInt(), 10, 0xFF232B38.toInt())
            clipToOutline = true
            setPadding(dp(activity, 1), dp(activity, 1), dp(activity, 1), dp(activity, 1))
        }
        val table = TableLayout(activity)
        val columns = rows.maxOf { it.size }
        rows.forEachIndexed { rowIndex, cells ->
            val header = rowIndex == 0
            val fill = if (header) 0xFF141922.toInt() else if (rowIndex % 2 == 1) 0xFF080A0E.toInt() else 0xFF0C1018.toInt()
            val row = TableRow(activity).apply { setBackgroundColor(fill) }
            repeat(columns) { column ->
                val value = cells.getOrElse(column) { "" }
                val styled = SpannableStringBuilder().apply { appendInlineMarkdown(this, value) }
                row.addView(label(activity, styled, 12, if (header) GOLD else FOREGROUND).apply {
                    if (header) typeface = Typeface.DEFAULT_BOLD
                    setTextIsSelectable(true)
                    minimumWidth = dp(activity, 96); maxWidth = dp(activity, 320)
                    gravity = Gravity.TOP or Gravity.START
                    val vertical = dp(activity, if (header) 7 else 6)
                    setPadding(dp(activity, 10), vertical, dp(activity, 10), vertical)
                    background = LayerDrawable(arrayOf(
                        GradientDrawable().apply { setColor(if (header) 0xFF232B38.toInt() else 0xFF1F2633.toInt()) },
                        InsetDrawable(GradientDrawable().apply { setColor(fill) }, 0, 0,
                            if (column < columns - 1) dp(activity, 1) else 0, dp(activity, 1))
                    ))
                }, TableRow.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            table.addView(row, TableLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val scroll = HorizontalScrollView(activity).apply {
            isFillViewport = true
            addView(table, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        tableCard.addView(scroll, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        parent.addView(tableCard, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(activity, 8); bottomMargin = dp(activity, 8)
        })
    }

    private fun addTextPart(activity: ProxyActivity, parent: LinearLayout, text: String) {
        if (text.isBlank()) return
        parent.addView(label(activity, markdownText(text), 13, FOREGROUND).apply { setTextIsSelectable(true) })
    }

    private fun markdownText(text: String): SpannableStringBuilder {
        val spans = SpannableStringBuilder()
        val headingPattern = Regex("""^#{1,3}[ \t]+(.+)$""")
        val bulletPattern = Regex("""^[-*][ \t]+""")
        text.split('\n').forEachIndexed { index, line ->
            if (index > 0) spans.append('\n')
            val heading = headingPattern.matchEntire(line)
            val start = spans.length
            val body = heading?.groupValues?.get(1) ?: bulletPattern.replaceFirst(line, "• ")
            appendInlineMarkdown(spans, body)
            if (heading != null && spans.length > start) {
                val flags = android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                spans.setSpan(StyleSpan(Typeface.BOLD), start, spans.length, flags)
                spans.setSpan(RelativeSizeSpan(1.16f), start, spans.length, flags)
                // The surrounding TextView already supplies #F2F4F7; keep inline code's gold ink.
            }
        }
        return spans
    }

    private fun appendInlineMarkdown(spans: SpannableStringBuilder, text: String) {
        // Code is opaque; emphasis is parsed only outside backticks. Unmatched markers stay literal.
        val pattern = Regex("""`([^`\n]+)`|\*\*(.+?)\*\*(?!\*)|(?<!\*)\*([^*\n]+)\*(?!\*)""")
        var offset = 0
        pattern.findAll(text).forEach { match ->
            spans.append(text.substring(offset, match.range.first))
            val start = spans.length
            val code = match.groups[1]?.value
            val flags = android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            if (code != null) {
                spans.append(code)
                spans.setSpan(TypefaceSpanCompat(Typeface.MONOSPACE), start, spans.length, flags)
                spans.setSpan(ForegroundColorSpan(0xFFD6B56D.toInt()), start, spans.length, flags)
                spans.setSpan(BackgroundColorSpan(0xFF1A222D.toInt()), start, spans.length, flags)
            } else {
                val bold = match.groups[2]?.value
                appendInlineMarkdown(spans, bold ?: match.groups[3]!!.value)
                spans.setSpan(if (bold != null) StyleSpan(Typeface.BOLD) else StyleSpan(Typeface.ITALIC), start, spans.length, flags)
            }
            offset = match.range.last + 1
        }
        spans.append(text.substring(offset))
    }

    private fun updateHud() {
        val textView = contextHud ?: return
        val activity = activityRef.get() ?: return
        val selection = config.activeSelection
        val model = config.profiles.firstOrNull { it.id == selection?.profileId }?.models?.firstOrNull { it.id == selection?.modelId }
        val context = model?.contextWindow ?: 128_000
        val contents = synchronized(state) { state.messages.sumOf { it.content.length } + state.activeAssistant.length + state.inputDraft.length }
        val used = state.usage.inputTokens.takeIf { it > 0 } ?: (contents + 3) / 4
        val ratio = used.toDouble() / context.coerceAtLeast(1)
        val percent = (ratio * 100).toInt()
        textView.text = "Context $percent% · In ${compact(state.usage.inputTokens)} · Out ${compact(state.usage.outputTokens)}"
        textView.contentDescription = "${textView.text}. ${compact(used)} of ${compact(context)} context tokens"
        progress?.apply {
            progress = (ratio.coerceIn(0.0, 1.0) * 1000).toInt()
            progressTintList = ColorStateList.valueOf(when {
                percent >= 90 -> 0xFFE05252.toInt()
                percent >= 70 -> 0xFFE2A64B.toInt()
                else -> GOLD
            })
        }
        contextChip?.apply {
            visibility = if (state.activeContext.isBlank()) View.GONE else View.VISIBLE
        }
        contextLabel?.text = state.activeContext
        contextStatus?.text = when (state.activeContext) {
            "@repeater" -> "request attached"
            "@history" -> "traffic index attached"
            "@proxy" -> "paused flow attached"
            else -> ""
        }
        composer?.hint = when (state.activeContext) {
            "@repeater" -> "Ask AI about this request..."
            "@history" -> "Ask AI about captured traffic..."
            else -> "Ask AI Assistant..."
        }
        mentionList?.setBackgroundColor(0xFF080A0E.toInt())
    }

    private fun updateMentionSuggestions() {
        val activity = activityRef.get() ?: return
        val input = composer ?: return
        val cursor = input.selectionStart.coerceAtLeast(0)
        val before = input.text?.toString()?.take(cursor).orEmpty()
        val at = before.lastIndexOf('@')
        if (at < 0 || before.substring(at).any { it.isWhitespace() }) {
            mentionList?.visibility = View.GONE
            return
        }
        val query = before.substring(at).lowercase(java.util.Locale.ROOT)
        val choices = mutableListOf("@history", "@repeater")
        val tabs = bridge.listRepeaterTabs().lineSequence().mapNotNull { Regex("Tab ([0-9]+)").find(it)?.groupValues?.get(1) }.distinct()
        choices += tabs.map { "@repeater#$it" }
        if (bridge.readPausedProxy(800, true).isNotBlank()) choices += "@proxy"
        if (query.startsWith("@history#")) choices += bridge.listHistoryIndex(12, config.smartJunkFilter).map { "@history#${it.id}" }
        val filtered = choices.distinct().filter { it.startsWith(query, true) }.take(8)
        val box = mentionList ?: return
        box.removeAllViews()
        filtered.forEach { item ->
            box.addView(label(activity, item, 12, FOREGROUND).apply {
                setPadding(dp(activity, 8), dp(activity, 7), dp(activity, 8), dp(activity, 7))
                isClickable = true; isFocusable = true
                setOnClickListener {
                    val current = input.text?.toString().orEmpty()
                    val end = input.selectionStart.coerceAtLeast(0)
                    val start = current.lastIndexOf('@', (end - 1).coerceAtLeast(0))
                    if (start >= 0) {
                        val replaceEnd = current.indexOfFirstFrom(start) { it.isWhitespace() }.let { if (it < 0 || it > end) end else it }
                        val updated = current.substring(0, start) + item + " " + current.substring(replaceEnd)
                        input.setText(updated); input.setSelection((start + item.length + 1).coerceAtMost(updated.length))
                    }
                    box.visibility = View.GONE
                }
            })
        }
        box.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showModelPicker() {
        val activity = activityRef.get() ?: return
        if (detached || !state.visible || activity.isFinishing || activity.isDestroyed) return
        modelPickerDialog?.dismiss()
        val pickerCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = surface(activity, 0xFF0F141D.toInt(), 12, 0xFF232B38.toInt())
            foreground = surface(activity, android.graphics.Color.TRANSPARENT, 12, 0xFF232B38.toInt())
            setPadding(dp(activity, 1), dp(activity, 1), dp(activity, 1), dp(activity, 1))
            clipToOutline = true
            elevation = dp(activity, 10).toFloat()
        }
        pickerCard.addView(label(activity, "AI Profile · Model", 12, 0xFFC5D0DC.toInt()).apply {
            typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(0xFF141922.toInt())
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
        }, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        fun addRow(title: String, active: Boolean, onSelect: () -> Unit) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(activity, 48)
                setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
                isClickable = true; isFocusable = true; isSelected = active
                contentDescription = "$title, ${if (active) "selected" else "not selected"}"
                setOnClickListener { modelPickerDialog?.dismiss(); onSelect() }
            }
            row.addView(View(activity).apply {
                background = circle(activity, if (active) GOLD else 0xFF4B5565.toInt(), android.graphics.Color.TRANSPARENT)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(activity, 8), dp(activity, 8)).apply { marginEnd = dp(activity, 10) })
            row.addView(label(activity, title, 13, if (active) GOLD else 0xFFF2F4F7.toInt()).apply {
                if (active) typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            rows.addView(row, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
            rows.addView(View(activity).apply { setBackgroundColor(0xFF1F2633.toInt()) }, LinearLayout.LayoutParams(MATCH, dp(activity, 1)))
        }
        config.profiles.forEach { profile ->
            if (profile.models.isEmpty() || profile.apiKey.isBlank()) {
                addRow("${profile.name} · Add API Key", false) { editProfile(profile) }
            } else profile.models.forEach { model ->
                val active = config.activeSelection == AiSelection(profile.id, model.id)
                addRow("${profile.name} · ${modelDisplayLabel(model)}", active) {
                    config = config.copy(activeSelection = AiSelection(profile.id, model.id))
                    persistConfig(); rebuildWindow(); updateHud()
                }
            }
        }
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cap = dp(activity, (activity.resources.configuration.screenHeightDp * .45f).toInt())
                val height = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) cap
                    else minOf(cap, View.MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
            }
        }.apply { addView(rows) }
        pickerCard.addView(scroll, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        pickerCard.addView(label(activity, "Add API Key / Profile", 13, 0xFFF2F4F7.toInt()).apply {
            setBackgroundColor(0xFF141922.toInt())
            minimumHeight = dp(activity, 48); gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
            isClickable = true; isFocusable = true
            setOnClickListener { modelPickerDialog?.dismiss(); editProfile(null) }
        }, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        val dialog = AlertDialog.Builder(activity).create()
        dialog.setView(pickerCard, 0, 0, 0, 0)
        dialog.setCanceledOnTouchOutside(true)
        modelPickerDialog = dialog
        showDialog(dialog)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(minOf((activity.resources.displayMetrics.widthPixels * .90f).toInt(), dp(activity, 420)), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun showChatMenu(anchor: View) {
        val activity = activityRef.get() ?: return
        if (detached || !state.visible || activity.isFinishing || activity.isDestroyed || !anchor.isAttachedToWindow) return
        sessionMenuPopup?.dismiss()
        val menuCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = surface(activity, 0xFF0F141D.toInt(), 12, 0xFF232B38.toInt())
            clipToOutline = true
            setPadding(dp(activity, 1), dp(activity, 1), dp(activity, 1), dp(activity, 1))
        }
        menuCard.addView(label(activity, "Session", 12, 0xFFC5D0DC.toInt()).apply {
            typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(0xFF141922.toInt())
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
        })
        fun addRow(title: String, ink: Int, dot: Boolean = false, active: Boolean = false, onSelect: () -> Unit) {
            if (menuCard.childCount > 1) menuCard.addView(View(activity).apply {
                setBackgroundColor(0xFF1F2633.toInt())
            }, LinearLayout.LayoutParams(MATCH, dp(activity, 1)))
            val row = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(activity, 48)
                setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
                isClickable = true; isFocusable = true; isSelected = active
                contentDescription = if (active) "$title, current chat view" else title
                background = RippleDrawable(ColorStateList.valueOf(0x268E9BAE), null,
                    GradientDrawable().apply { setColor(android.graphics.Color.WHITE) })
                setOnClickListener { sessionMenuPopup?.dismiss(); onSelect() }
            }
            if (dot) row.addView(View(activity).apply {
                background = circle(activity, GOLD, GOLD)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(activity, 6), dp(activity, 6)).apply { marginEnd = dp(activity, 8) })
            row.addView(label(activity, title, 13, ink).apply { if (active) typeface = Typeface.DEFAULT_BOLD })
            menuCard.addView(row, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        fun changeSession(action: () -> Unit) {
            if (state.streaming) Toast.makeText(activity, "Stop the response before changing the session", Toast.LENGTH_SHORT).show()
            else action()
        }
        addRow("Chat", if (state.visible) GOLD else FOREGROUND, active = state.visible) { /* Already in the chat view. */ }
        addRow("New Session", FOREGROUND, dot = true) {
            changeSession {
                state.messages.clear(); state.usage = AiUsage(); state.activeAssistant = ""; state.lastError = ""; state.status = ""
                state.activeContext = ""; state.inputDraft = ""; composer?.setText("")
                renderMessages()
            }
        }
        addRow("Compact Context", 0xFFC5D0DC.toInt()) {
            changeSession {
                val compacted = AiContextBuilder.compactHistory(state.messages.toList(), 20, 60_000)
                state.messages.clear(); state.messages.addAll(compacted); renderMessages()
            }
        }
        addRow("Clear Chat", 0xFFCC5652.toInt()) {
            changeSession {
                state.messages.clear(); state.usage = AiUsage(); state.activeAssistant = ""; state.lastError = ""; state.status = ""
                renderMessages()
            }
        }
        val popup = PopupWindow(menuCard, minOf(dp(activity, 240), (activity.resources.displayMetrics.widthPixels * .90f).toInt()),
            ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(surface(activity, 0xFF0F141D.toInt(), 12, 0xFF232B38.toInt()))
            elevation = dp(activity, 10).toFloat()
            isOutsideTouchable = true
            setOnDismissListener { if (sessionMenuPopup === this) sessionMenuPopup = null }
        }
        sessionMenuPopup = popup
        try {
            popup.showAsDropDown(anchor, 0, dp(activity, 4), Gravity.END)
        } catch (_: android.view.WindowManager.BadTokenException) {
            runCatching { popup.dismiss() }
            if (sessionMenuPopup === popup) sessionMenuPopup = null
        }
    }

    private fun showSettings(openProfiles: Boolean = false) {
        val activity = activityRef.get() ?: return
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 8)) }
        val tabs = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = surface(activity, 0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
            setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 4), dp(activity, 4))
        }
        val pages = FrameLayout(activity)
        val profilePage = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val agentPage = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply { isFillViewport = true; addView(pages) }
        fun fillProfiles() {
            profilePage.removeAllViews()
            config.profiles.forEach { profile ->
                val active = config.activeSelection?.profileId == profile.id
                val profileCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = surface(activity, 0xFF141922.toInt(), 10, if (active) 0xFF6E5B2B.toInt() else 0xFF232B38.toInt())
                    setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12))
                }
                val heading = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                heading.addView(View(activity).apply {
                    background = surface(activity, if (active) GOLD else 0xFF4B5565.toInt(), 4, android.graphics.Color.TRANSPARENT)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(activity, 7), dp(activity, 7)).apply { marginEnd = dp(activity, 8) })
                heading.addView(label(activity, profile.name, 14, FOREGROUND).apply {
                    setTypeface(typeface, Typeface.BOLD); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                    contentDescription = "${profile.name}, ${if (active) "active profile" else "inactive profile"}"
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val provider = when (profile.protocol) {
                    AiProtocol.OPENAI -> "OpenAI"
                    AiProtocol.OPENAI_COMPATIBLE -> "Compatible"
                    AiProtocol.ANTHROPIC -> "Anthropic"
                }
                heading.addView(label(activity, "$provider · ${profile.models.size}", 10, 0xFFC5D0DC.toInt()).apply {
                    background = surface(activity, 0xFF0F141D.toInt(), 12, 0xFF2D3542.toInt())
                    setPadding(dp(activity, 8), dp(activity, 5), dp(activity, 8), dp(activity, 5))
                    contentDescription = "$provider, ${profile.models.size} models"
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(activity, 8) })
                profileCard.addView(heading)
                val modelRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                val modelPreview = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                profile.models.take(3).forEach { model ->
                    modelPreview.addView(label(activity, modelDisplayLabel(model), 11, 0xFFC5D0DC.toInt()).apply {
                        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                        contentDescription = "${modelDisplayLabel(model)}, ${displayModelId(model.id)}"
                        background = surface(activity, 0xFF0F141D.toInt(), 6, 0xFF232B38.toInt())
                        setPadding(dp(activity, 8), dp(activity, 5), dp(activity, 8), dp(activity, 5))
                    }, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(activity, 4) })
                }
                if (profile.models.size > 3) modelPreview.addView(label(activity, "+${profile.models.size - 3} more models", 10, MUTED))
                if (profile.models.isEmpty()) modelPreview.addView(label(activity, "No models configured", 11, MUTED))
                modelRow.addView(modelPreview, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (!active && profile.models.isNotEmpty()) {
                    modelRow.addView(actionText(activity, "Set Active") {
                        config = config.copy(activeSelection = AiSelection(profile.id, profile.models.first().id))
                        persistConfig(); fillProfiles(); rebuildWindow()
                    }.apply { setPadding(dp(activity, 10), 0, 0, 0) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 48)))
                }
                profileCard.addView(modelRow, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(activity, 10) })
                val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                fun cardAction(title: String, ink: Int, callback: () -> Unit) {
                    actions.addView(settingsButton(activity, title, ink, 0xFF0F141D.toInt(), 0xFF2D3542.toInt(), 6, 10).apply {
                        contentDescription = "$title ${profile.name}"
                        setOnClickListener { callback() }
                    }, LinearLayout.LayoutParams(0, dp(activity, 48), 1f).apply { if (actions.childCount > 0) marginStart = dp(activity, 8) })
                }
                cardAction("Edit", FOREGROUND) { editProfile(profile, ::fillProfiles) }
                cardAction("Clone", 0xFFC5D0DC.toInt()) { duplicateProfile(profile, ::fillProfiles); fillProfiles() }
                cardAction("Delete", 0xFFCC5652.toInt()) {
                    config = config.copy(profiles = config.profiles - profile,
                        activeSelection = config.activeSelection?.takeIf { it.profileId != profile.id })
                    persistConfig(); fillProfiles()
                }
                profileCard.addView(actions)
                profilePage.addView(profileCard, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(activity, 8) })
            }
            profilePage.addView(settingsButton(activity, "+ Add Profile", GOLD, 0xFF0F141D.toInt(), 0xFF4A3E1F.toInt(), 10).apply {
                setOnClickListener { editProfile(null, ::fillProfiles) }
            }, LinearLayout.LayoutParams(MATCH, dp(activity, 48)))
        }
        fillProfiles()
        buildAgentPage(activity, agentPage)
        pages.addView(profilePage, FrameLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        pages.addView(agentPage, FrameLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        agentPage.visibility = View.GONE
        val dialog = AlertDialog.Builder(activity).setTitle("AI Settings").setView(body)
            .setPositiveButton("Done", null).create()
        fun selectTab(index: Int) {
            profilePage.visibility = if (index == 0) View.VISIBLE else View.GONE
            agentPage.visibility = if (index == 1) View.VISIBLE else View.GONE
            for (position in 0 until tabs.childCount) {
                (tabs.getChildAt(position) as TextView).apply {
                    isSelected = position == index
                    setTextColor(if (isSelected) GOLD else MUTED)
                    setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                    background = if (isSelected) surface(activity, 0xFF1C2330.toInt(), 6, GOLD) else null
                }
            }
        }
        listOf("Profiles", "Agent & Limits").forEachIndexed { index, title ->
            tabs.addView(actionText(activity, title) { selectTab(index) }, LinearLayout.LayoutParams(0, dp(activity, 48), 1f).apply {
                if (index > 0) marginStart = dp(activity, 4)
            })
        }
        selectTab(0)
        body.addView(tabs, LinearLayout.LayoutParams(MATCH, dp(activity, 56)).apply { bottomMargin = dp(activity, 12) })
        val pageHeight = (activity.resources.configuration.screenHeightDp - 260).coerceIn(120, 420)
        body.addView(scroll, LinearLayout.LayoutParams(MATCH, dp(activity, pageHeight)))
        dialog.setOnShowListener { styleSettingsDialog(activity, dialog) }
        showDialog(dialog)
        if (openProfiles) { profilePage.visibility = View.VISIBLE; agentPage.visibility = View.GONE }
    }

    private fun buildAgentPage(activity: ProxyActivity, page: LinearLayout) {
        val agent = EditText(activity).apply {
            hint = "Additional instructions for this assistant"
            setTextColor(FOREGROUND); setHintTextColor(MUTED)
            minLines = 4; maxLines = 10
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            background = surface(activity, 0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
            setPadding(dp(activity, 9), dp(activity, 8), dp(activity, 9), dp(activity, 8))
            setText(runCatching { vault(activity).loadAgentMd() }.getOrDefault(""))
        }
        val estimate = label(activity, "Estimated tokens: ${AiContextBuilder.estimateTokens(agent.text.toString())}", 10, MUTED)
        agent.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { estimate.text = "Estimated tokens: ${AiContextBuilder.estimateTokens(s?.toString().orEmpty())}" }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        page.addView(label(activity, "agent.md", 12, GOLD))
        page.addView(agent, LinearLayout.LayoutParams(MATCH, dp(activity, 150)))
        page.addView(estimate)
        val agentActions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        agentActions.addView(actionText(activity, "Save") {
            runCatching { vault(activity).saveAgentMd(agent.text.toString()) }.onSuccess { Toast.makeText(activity, "Saved", Toast.LENGTH_SHORT).show() }
                .onFailure { Toast.makeText(activity, it.message ?: "Save failed", Toast.LENGTH_LONG).show() }
        }, LinearLayout.LayoutParams(0, dp(activity, 42), 1f))
        agentActions.addView(actionText(activity, "Reset") {
            runCatching { vault(activity).clearAgentMd() }; agent.setText("")
        }, LinearLayout.LayoutParams(0, dp(activity, 42), 1f))
        page.addView(agentActions)
        val appGuide = runCatching { vault(activity).loadBundledAppMd() }.getOrDefault("")
        val preview = TextView(activity).apply {
            text = "Bundled app.md · ${AiContextBuilder.estimateTokens(appGuide)} tokens\nTap to preview"
            setTextColor(MUTED); textSize = 11f
            setOnClickListener { text = if (text.toString().contains("Tap to preview")) "Bundled app.md · ${AiContextBuilder.estimateTokens(appGuide)} tokens\n$appGuide" else "Bundled app.md · ${AiContextBuilder.estimateTokens(appGuide)} tokens\nTap to preview" }
        }
        page.addView(preview, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(activity, 8) })
        listOf(
            "Smart Junk Filter (Skip CONNECT, trackers, static assets, OPTIONS)" to config.smartJunkFilter,
            "Strip noise headers" to config.stripNoiseHeaders,
        ).forEachIndexed { index, pair ->
            val check = android.widget.CheckBox(activity).apply { text = pair.first; isChecked = pair.second; setTextColor(FOREGROUND) }
            check.setOnCheckedChangeListener { _, checked ->
                config = if (index == 0) config.copy(smartJunkFilter = checked) else config.copy(stripNoiseHeaders = checked)
                persistConfig()
            }
            page.addView(check)
        }
    }

    private fun editProfile(existing: AiProfile?, onSaved: (() -> Unit)? = null) {
        val activity = activityRef.get() ?: return
        val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(activity, 14), dp(activity, 6), dp(activity, 14), 0) }
        fun sectionTitle(value: String) = label(activity, value, 11, MUTED).apply {
            setPadding(0, dp(activity, 5), 0, dp(activity, 3))
        }
        fun field(title: String, hintText: String, value: String = "", password: Boolean = false, multiLine: Boolean = false): EditText {
            column.addView(sectionTitle(title), LinearLayout.LayoutParams(MATCH, dp(activity, 24)))
            return EditText(activity).apply {
                hint = hintText; setText(value); setTextColor(FOREGROUND); setHintTextColor(MUTED); textSize = 14f
                inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else InputType.TYPE_CLASS_TEXT or if (multiLine) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
                if (multiLine) { minLines = 2; maxLines = 6; setSingleLine(false) }
                background = surface(activity, 0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
                setPadding(dp(activity, 9), dp(activity, 6), dp(activity, 9), dp(activity, 6))
            }.also { column.addView(it, LinearLayout.LayoutParams(MATCH, if (multiLine) dp(activity, 78) else dp(activity, 44)).apply { bottomMargin = dp(activity, 6) }) }
        }
        val name = field("Profile Name", "e.g. OpenAI, Anthropic, Xingchi", existing?.name.orEmpty())
        val providers = AiProtocol.values().toList()
        column.addView(sectionTitle("Provider"), LinearLayout.LayoutParams(MATCH, dp(activity, 24)))
        val protocol = android.widget.Spinner(activity).apply {
            adapter = object : android.widget.ArrayAdapter<String>(activity, android.R.layout.simple_spinner_dropdown_item, providers.map { it.displayName }) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    (super.getView(position, convertView, parent) as TextView).apply {
                        setTextColor(FOREGROUND); textSize = 14f; gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(activity, 10), 0, 0, 0)
                    }
                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                    (super.getDropDownView(position, convertView, parent) as TextView).apply {
                        setTextColor(FOREGROUND); textSize = 14f; minHeight = dp(activity, 48)
                        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
                    }
            }
            background = null
            setPadding(0, 0, dp(activity, 32), 0)
            contentDescription = "Provider"
            setPopupBackgroundDrawable(surface(activity, 0xFF0F141D.toInt(), 8, 0xFF232B38.toInt()))
            setSelection(providers.indexOf(existing?.protocol ?: AiProtocol.OPENAI).coerceAtLeast(0))
        }
        val providerSelector = FrameLayout(activity).apply {
            background = surface(activity, 0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
            addView(protocol, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(label(activity, "▾", 16, GOLD).apply {
                gravity = Gravity.CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(activity, 32), MATCH, Gravity.END))
        }
        column.addView(providerSelector, LinearLayout.LayoutParams(MATCH, dp(activity, 48)).apply { bottomMargin = dp(activity, 6) })
        val providerHint = label(activity, "", 11, 0xFF8E9BAE.toInt())
        column.addView(providerHint, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(activity, 6)
        })
        fun providerHintText(selected: AiProtocol): String = when (selected) {
            AiProtocol.OPENAI -> "Uses /v1/responses by default (with /chat/completions fallback)"
            AiProtocol.OPENAI_COMPATIBLE -> "Uses /v1/chat/completions (auto-switches to /responses if required)"
            AiProtocol.ANTHROPIC -> "Uses /v1/messages with prompt caching"
        }
        val initialProtocol = existing?.protocol ?: AiProtocol.OPENAI
        providerHint.text = providerHintText(initialProtocol)
        val base = field("Base URL", "https://api.openai.com/v1", existing?.baseUrl ?: defaultAiBaseUrl(initialProtocol))
        var previousDefaultUrl = defaultAiBaseUrl(initialProtocol)
        protocol.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = providers.getOrElse(position) { AiProtocol.OPENAI }
                providerHint.text = providerHintText(selected)
                if (base.text.toString().trim() == previousDefaultUrl || base.text.isNullOrBlank())
                    base.setText(defaultAiBaseUrl(selected))
                previousDefaultUrl = defaultAiBaseUrl(selected)
            }
        }
        val key = field("API Key", if (existing?.apiKey.isNullOrBlank()) "Paste provider API key" else "Leave blank to keep saved key", password = true)
        val initialModels = existing?.models?.joinToString("\n") {
            if (it.label.isBlank()) "${it.id}:${it.contextWindow}" else "${it.id}:${it.contextWindow}|${it.label}"
        }.orEmpty()
        val modelsLabelRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        modelsLabelRow.addView(sectionTitle("Model IDs (comma or newline separated)"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(activity, 8) })
        val fetch = settingsButton(activity, "Fetch Models", GOLD, 0xFF181E29.toInt(), 0xFF6E5B2B.toInt(), 6, 8).apply {
            textSize = 12f
        }
        modelsLabelRow.addView(fetch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 48)))
        column.addView(modelsLabelRow, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        val models = EditText(activity).apply {
            hint = "model_id, model_id:context_window, or model_id|Display Name"
            setText(initialModels); setTextColor(FOREGROUND); setHintTextColor(MUTED); textSize = 14f
            minLines = 2; maxLines = 6; setSingleLine(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            background = surface(activity, 0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
            setPadding(dp(activity, 9), dp(activity, 6), dp(activity, 9), dp(activity, 6))
        }
        column.addView(models, LinearLayout.LayoutParams(MATCH, dp(activity, 78)).apply { bottomMargin = dp(activity, 3) })
        val preview = label(activity, "", 11, 0xFFC5D0DC.toInt()).apply {
            visibility = View.GONE; setLineSpacing(dp(activity, 3).toFloat(), 1f)
            setPadding(dp(activity, 2), dp(activity, 5), dp(activity, 2), dp(activity, 8))
        }
        column.addView(preview, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        val fetchStatus = label(activity, "", 10, MUTED).apply { visibility = View.GONE; setPadding(dp(activity, 2), 0, 0, dp(activity, 4)) }
        column.addView(fetchStatus, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
        val fetchedLabels = linkedMapOf<String, String>()
        val fetchedSpecs = linkedMapOf<String, AiModelSpec>()
        fun refreshPreview() {
            val specs = parseModelSpecs(models.text.toString(), fetchedLabels)
            val summaries = specs.take(4).map { spec ->
                val context = fetchedSpecs[spec.id]?.contextWindow ?: spec.contextWindow
                "${modelDisplayLabel(spec)} · ${compact(context).replace(".0k", "k")} ctx"
            }
            preview.text = if (specs.isEmpty()) "" else "Models (${specs.size}):\n${summaries.joinToString("\n")}" +
                if (specs.size > 4) "\n+${specs.size - 4} more models" else ""
            preview.contentDescription = "Detected: ${specs.joinToString("; ") { modelDisplayLabel(it) }}"
            preview.visibility = if (specs.isEmpty()) View.GONE else View.VISIBLE
        }
        models.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = refreshPreview()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        val http = android.widget.CheckBox(activity).apply {
            text = "Allow HTTP for custom local/LAN endpoint"; textSize = 12f; minHeight = dp(activity, 48)
            setTextColor(0xFFC5D0DC.toInt()); buttonTintList = ColorStateList.valueOf(GOLD)
            isChecked = existing?.allowInsecureHttp ?: false
        }
        column.addView(http)
        val scroll = ScrollView(activity).apply { addView(column) }
        lateinit var dialog: AlertDialog
        fun showFetchedPicker(specs: List<AiModelSpec>) {
            val selected = BooleanArray(specs.size) { true }
            val search = EditText(activity).apply {
                hint = "Search model name or ID"; setTextColor(FOREGROUND); setHintTextColor(MUTED); textSize = 13f
                setSingleLine(true); background = surface(activity, 0xFF080A0E.toInt(), 7, 0xFF232B38.toInt())
                setPadding(dp(activity, 9), dp(activity, 5), dp(activity, 9), dp(activity, 5))
            }
            val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            fun renderModels() {
                val query = search.text.toString().trim()
                list.removeAllViews()
                specs.forEachIndexed { index, spec ->
                    if (query.isNotBlank() && !displayModelId(spec.id).contains(query, true) && !spec.label.contains(query, true)) return@forEachIndexed
                    list.addView(android.widget.CheckBox(activity).apply {
                        text = "${spec.label.ifBlank { deriveModelLabel(spec.id) }}\n${displayModelId(spec.id)}"
                        textSize = 12f; setTextColor(FOREGROUND); isChecked = selected[index]; minHeight = dp(activity, 44)
                        setOnCheckedChangeListener { _, checked -> selected[index] = checked }
                    })
                }
            }
            search.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = renderModels()
                override fun afterTextChanged(s: Editable?) = Unit
            })
            val selectionActions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            selectionActions.addView(smallAction(activity, "Select All") { selected.indices.forEach { selected[it] = true }; renderModels() })
            selectionActions.addView(smallAction(activity, "Clear") { selected.indices.forEach { selected[it] = false }; renderModels() })
            val modelScroll = ScrollView(activity).apply { addView(list) }
            val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(activity, 12), 0, dp(activity, 12), 0) }
            body.addView(search, LinearLayout.LayoutParams(MATCH, dp(activity, 42)))
            body.addView(selectionActions, LinearLayout.LayoutParams(MATCH, dp(activity, 38)))
            body.addView(modelScroll, LinearLayout.LayoutParams(MATCH, dp(activity, 260)))
            renderModels()
            val picker = AlertDialog.Builder(activity).setTitle("Select Models").setView(body)
                .setNegativeButton("Cancel", null).setPositiveButton("Use Selected", null).create()
            picker.setOnShowListener {
                picker.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val chosen = specs.filterIndexed { index, _ -> selected[index] }
                    if (chosen.isEmpty()) Toast.makeText(activity, "Select at least one model.", Toast.LENGTH_SHORT).show()
                    else {
                        fetchedLabels.clear(); fetchedSpecs.clear()
                        chosen.forEach { fetchedLabels[it.id] = it.label; fetchedSpecs[it.id] = it }
                        models.setText(chosen.joinToString("\n") { "${it.id}|${it.label.ifBlank { deriveModelLabel(it.id) }}" })
                        fetchStatus.text = "Fetched ${chosen.size} models."
                        fetchStatus.visibility = View.VISIBLE
                        picker.dismiss()
                    }
                }
            }
            modelPickerDialog = picker
            showDialog(picker)
        }
        fetch.setOnClickListener {
            val proto = providers.getOrElse(protocol.selectedItemPosition) { AiProtocol.OPENAI }
            val enteredKey = key.text.toString().ifBlank { existing?.apiKey.orEmpty() }
            val enteredBaseUrl = base.text.toString().trim()
            val allowHttp = http.isChecked
            if (enteredBaseUrl.isBlank() || enteredKey.isBlank()) {
                fetchStatus.text = "Enter a Base URL and API Key to fetch models."
                fetchStatus.visibility = View.VISIBLE
                return@setOnClickListener
            }
            fetch.isEnabled = false
            fetchStatus.text = "Fetching models…"
            fetchStatus.visibility = View.VISIBLE
            try {
                worker.execute {
                    val result = runCatching { fetchModels(proto, enteredBaseUrl, enteredKey, allowHttp) }
                    uiHandler.post {
                        if (detached || !dialog.isShowing) return@post
                        fetch.isEnabled = true
                        result.onSuccess { specs ->
                            fetchedLabels.clear(); fetchedSpecs.clear()
                            specs.forEach { fetchedLabels[it.id] = it.label; fetchedSpecs[it.id] = it }
                            if (specs.size == 1) {
                                val spec = specs.single()
                                models.setText("${spec.id}|${spec.label.ifBlank { deriveModelLabel(spec.id) }}")
                                fetchStatus.text = "Fetched 1 model."
                                fetchStatus.visibility = View.VISIBLE
                            } else {
                                fetchStatus.text = "Fetched ${specs.size} models. Select one or more."
                                fetchStatus.visibility = View.VISIBLE
                                showFetchedPicker(specs)
                            }
                        }.onFailure {
                            fetchStatus.text = it.message?.take(300) ?: "Model fetch failed."
                            fetchStatus.visibility = View.VISIBLE
                        }
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                fetch.isEnabled = true
                fetchStatus.text = "AI worker is busy."
            }
        }
        dialog = AlertDialog.Builder(activity).setTitle(if (existing == null) "Add AI Profile" else "Edit AI Profile")
            .setView(scroll).setNegativeButton("Cancel", null).setPositiveButton("Save", null).create()
        dialog.setOnShowListener {
            styleSettingsDialog(activity, dialog)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val proto = providers.getOrElse(protocol.selectedItemPosition) { AiProtocol.OPENAI }
                val parsedModels = parseModelSpecs(models.text.toString(), fetchedLabels).map { parsed ->
                    fetchedSpecs[parsed.id]?.let { fetched -> parsed.copy(contextWindow = fetched.contextWindow, label = fetched.label.ifBlank { parsed.label }) } ?: parsed
                }
                if (name.text.isNullOrBlank() || base.text.isNullOrBlank() || parsedModels.isEmpty()) {
                    Toast.makeText(activity, "Enter a name, base URL and at least one model.", Toast.LENGTH_LONG).show(); return@setOnClickListener
                }
                val profile = AiProfile(existing?.id ?: UUID.randomUUID().toString(), name.text.toString().trim(), proto,
                    base.text.toString().trim(), key.text.toString().ifBlank { existing?.apiKey.orEmpty() }, parsedModels, http.isChecked)
                val profiles = config.profiles.filterNot { it.id == profile.id } + profile
                val selection = config.activeSelection ?: parsedModels.firstOrNull()?.let { AiSelection(profile.id, it.id) }
                config = config.copy(profiles = profiles, activeSelection = selection)
                persistConfig(); dialog.dismiss(); onSaved?.invoke(); rebuildWindow()
            }
        }
        showDialog(dialog)
        refreshPreview()
    }

    private fun duplicateProfile(profile: AiProfile, onSaved: (() -> Unit)? = null) {
        val copy = profile.copy(id = UUID.randomUUID().toString(), name = "${profile.name} copy")
        config = config.copy(profiles = config.profiles + copy)
        persistConfig()
        editProfile(copy, onSaved)
    }

    private fun rebuildWindow() {
        sessionMenuPopup?.dismiss()
        modelPickerDialog?.dismiss()
        val wasVisible = state.visible
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        overlay = null; safeArea = null; card = null; chat = null; chatScroll = null
        composer = null; send = null; contextHud = null; progress = null; mentionList = null; contextChip = null; statusView = null
        sendIcon = null; contextLabel = null; contextStatus = null
        if (wasVisible) showWindow()
    }

    private fun loadConfig(): AiVaultConfig = activityRef.get()?.let { runCatching { vault(it).loadConfig() }.getOrDefault(AiVaultConfig()) } ?: AiVaultConfig()
    private fun persistConfig() { activityRef.get()?.let { runCatching { vault(it).saveConfig(config) } } }
    private fun vault(activity: ProxyActivity) = AiVault(activity.applicationContext)

    private fun selectorText(): String {
        val fallback = if (config.profiles.any { it.apiKey.isNotBlank() }) "Select model ▾" else "Add API Key ▾"
        val selection = config.activeSelection ?: return fallback
        val profile = config.profiles.firstOrNull { it.id == selection.profileId } ?: return fallback
        if (profile.apiKey.isBlank()) return "Add API Key ▾"
        val model = profile.models.firstOrNull { it.id == selection.modelId } ?: return "Select model ▾"
        return "${modelDisplayLabel(model)} ▾"
    }

    private fun modelDisplayLabel(model: AiModelSpec): String = model.label.trim()
        .replace(Regex("(?i)^models?\\s*:\\s*"), "")
        .ifBlank { deriveModelLabel(model.id).ifBlank { displayModelId(model.id) } }

    private fun displayModelId(modelId: String): String = modelId.trim()
        .replace(Regex("(?i)^models?\\s*:\\s*"), "")

    private fun showDialog(dialog: AlertDialog) {
        dialogs += dialog
        dialog.setOnDismissListener {
            dialogs.remove(dialog)
            if (modelPickerDialog === dialog) modelPickerDialog = null
        }
        dialog.show()
    }

    private fun setStatus(value: String) {
        state.status = value
        publish()
    }

    private fun publish() {
        uiHandler.post {
            val controller = currentController.get()?.get() ?: return@post
            if (!controller.detached) {
                controller.refreshComposerState()
                if (controller.state.visible) controller.renderMessages()
            }
        }
    }

    private fun hideKeyboard() {
        val activity = activityRef.get() ?: return
        composer?.let { view ->
            (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
            view.clearFocus()
        }
    }

    /** Dialog-only chrome: inset the visual surface without shrinking the native hit area. */
    private fun settingsButton(
        activity: ProxyActivity, title: String, ink: Int, fill: Int, border: Int,
        radius: Int = 8, verticalInset: Int = 0,
    ) = Button(activity).apply {
        text = title; textSize = 12f; isAllCaps = false; setTextColor(ink)
        setTypeface(typeface, Typeface.BOLD); includeFontPadding = false
        gravity = Gravity.CENTER; minWidth = 0; minimumWidth = 0
        minHeight = dp(activity, 48); minimumHeight = dp(activity, 48)
        elevation = 0f; stateListAnimator = null; backgroundTintList = null
        background = RippleDrawable(ColorStateList.valueOf(0x26D6B56D),
            InsetDrawable(surface(activity, fill, radius, border), 0, dp(activity, verticalInset), 0, dp(activity, verticalInset)),
            InsetDrawable(surface(activity, android.graphics.Color.WHITE, radius, android.graphics.Color.TRANSPARENT),
                0, dp(activity, verticalInset), 0, dp(activity, verticalInset)))
        setPadding(dp(activity, 10), 0, dp(activity, 10), 0)
    }

    private fun styleSettingsDialog(activity: ProxyActivity, dialog: AlertDialog) {
        dialog.window?.apply {
            setBackgroundDrawable(surface(activity, 0xFF0F141D.toInt(), 16, 0xFF232B38.toInt()))
            setLayout(minOf((activity.resources.displayMetrics.widthPixels * .94f).toInt(), dp(activity, 560)), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val buttons = listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)
            .map { dialog.getButton(it) }.filter { it.visibility == View.VISIBLE }
        val panel = buttons.firstOrNull()?.parent as? LinearLayout
        panel?.apply {
            setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 12))
            for (index in 0 until childCount) {
                val child = getChildAt(index)
                if (child !is Button) child.visibility = View.GONE
            }
        }
        buttons.forEachIndexed { index, button ->
            val primary = button === dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            button.apply {
                setTextColor(if (primary) 0xFF080A0E.toInt() else 0xFFC5D0DC.toInt())
                textSize = 12f; isAllCaps = true; setTypeface(typeface, Typeface.BOLD)
                minWidth = 0; minimumWidth = 0; minHeight = dp(activity, 48); minimumHeight = dp(activity, 48)
                setPadding(dp(activity, 12), 0, dp(activity, 12), 0)
                elevation = 0f; stateListAnimator = null; backgroundTintList = null
                val fill = if (primary) GOLD else 0xFF0F141D.toInt()
                val border = if (primary) GOLD else 0xFF232B38.toInt()
                background = RippleDrawable(ColorStateList.valueOf(0x268E9BAE), surface(activity, fill, 8, border),
                    surface(activity, android.graphics.Color.WHITE, 8, android.graphics.Color.TRANSPARENT))
                if (panel != null) layoutParams = LinearLayout.LayoutParams(0, dp(activity, 48), 1f).apply {
                    if (index > 0) marginStart = dp(activity, 8)
                }
            }
        }
    }

    private fun icon(activity: ProxyActivity, resource: String, ink: Int) = ImageView(activity).apply {
        setImageResource(activity.resources.getIdentifier(resource, "drawable", activity.packageName))
        imageTintList = ColorStateList.valueOf(ink)
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun circle(activity: ProxyActivity, fill: Int, border: Int, strokeDp: Float = 1f) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL; setColor(fill)
        setStroke((activity.resources.displayMetrics.density * strokeDp + .5f).toInt().coerceAtLeast(1), border)
    }

    private fun aiEmblem(activity: ProxyActivity, size: Int, glyph: Int, strokeDp: Float = 1f) = FrameLayout(activity).apply {
        background = circle(activity, 0xFF1A1915.toInt(), GOLD, strokeDp)
        minimumWidth = dp(activity, size); minimumHeight = dp(activity, size)
        addView(icon(activity, "ic_liquid_ai", GOLD), FrameLayout.LayoutParams(dp(activity, glyph), dp(activity, glyph), Gravity.CENTER))
    }

    private fun headerAction(activity: ProxyActivity, text: String, description: String, callback: (View) -> Unit) = FrameLayout(activity).apply {
        layoutParams = LinearLayout.LayoutParams(dp(activity, 48), dp(activity, 48))
        minimumWidth = dp(activity, 48); minimumHeight = dp(activity, 48)
        contentDescription = description; isClickable = true; isFocusable = true
        addView(label(activity, text, 20, FOREGROUND).apply {
            gravity = Gravity.CENTER
            background = circle(activity, 0xFF141922.toInt(), 0xFF2D3542.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(dp(activity, 34), dp(activity, 34), Gravity.CENTER))
        setOnClickListener { callback(it) }
    }

    private fun smallAction(activity: ProxyActivity, text: String, callback: () -> Unit) = label(activity, text, 10, GOLD).apply {
        gravity = Gravity.CENTER; setPadding(dp(activity, 7), dp(activity, 4), dp(activity, 7), dp(activity, 4))
        isClickable = true; isFocusable = true; setOnClickListener { callback() }
    }

    private fun actionText(activity: ProxyActivity, value: String, callback: () -> Unit) = label(activity, value, 12, GOLD).apply {
        gravity = Gravity.CENTER; isClickable = true; isFocusable = true; setOnClickListener { callback() }
    }

    private fun label(activity: ProxyActivity, value: CharSequence, size: Int, color: Int) = TextView(activity).apply {
        text = value; textSize = size.toFloat(); setTextColor(color); includeFontPadding = false
    }

    private fun compact(value: Int): String = when {
        value >= 1_000_000 -> "${value / 1_000_000}.${(value / 100_000) % 10}m"
        value >= 1_000 -> "${value / 1_000}.${(value / 100) % 10}k"
        else -> value.toString()
    }

    private fun dp(activity: ProxyActivity?, value: Int): Int = activity?.let { (value * it.resources.displayMetrics.density + .5f).toInt() } ?: value
    private fun surface(activity: ProxyActivity, color: Int, radius: Int, stroke: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(activity, radius).toFloat(); setStroke(dp(activity, 1), stroke)
    }

    private fun String.indexOfFirstFrom(start: Int, predicate: (Char) -> Boolean): Int {
        for (index in start until length) if (predicate(this[index])) return index
        return -1
    }

    private class TypefaceSpanCompat(private val typeface: Typeface) : android.text.style.MetricAffectingSpan() {
        override fun updateDrawState(tp: android.text.TextPaint) { tp.typeface = typeface }
        override fun updateMeasureState(tp: android.text.TextPaint) { tp.typeface = typeface }
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val MAX_MESSAGES = 50
        private const val STREAM_INTERVAL_MS = 70L
        private const val GOLD = 0xFFD6B56D.toInt()
        private const val FOREGROUND = 0xFFF2F4F7.toInt()
        private const val MUTED = 0xFF8E9BAE.toInt()
        private val HTTP_REQUEST = Regex("(?m)^[A-Z]{1,16} \\S+ HTTP/1\\.1\\r?$")
        private val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "t4xsuite-ai-worker").apply { isDaemon = true } }
        private val activeClient = AtomicReference<AiClient?>(null)
        private val currentController = AtomicReference<WeakReference<AiWindowController>?>(null)
        private val uiHandler = Handler(Looper.getMainLooper())
        private val streamRefresh = Runnable { currentController.get()?.get()?.flushStream() }

        private fun Handler.hasCallbacksCompat(runnable: Runnable): Boolean = if (Build.VERSION.SDK_INT >= 29) hasCallbacks(runnable) else false
    }
}
