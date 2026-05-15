package com.kafkasl.phonewhisper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max

class WhisperAccessibilityService : AccessibilityService() {

    companion object {
        var instance: WhisperAccessibilityService? = null
        private const val TAG = "PhoneWhisper"
        private const val SAMPLE_RATE = 16000
        private const val BTN_DP = 44
        private const val PAD_DP = 10
        private const val MARGIN_DP = 8
        private const val TAP_THRESHOLD_DP = 10
        private const val HIT_TOLERANCE_DP = 8
        private const val MIN_TOUCH_TARGET_DP = 56
        private const val RETRY_BUTTON_OFFSET_DP = 34
        private const val RING_DP = 128
        private const val RECORDING_MAX_SCALE = 2.4f
        private const val FEEDBACK_OFFSET_DP = 64
        private const val OVERLAY_REFRESH_DELAY_MS = 120L
        private const val OVERLAY_WATCHDOG_DELAY_MS = 350L
        private const val PREF_OVERLAY_VISUAL_X = "overlay_visual_x"
        private const val PREF_OVERLAY_VISUAL_Y = "overlay_visual_y"

        private const val COLOR_IDLE = 0xDD1C1C1E.toInt()
        private const val COLOR_RECORDING = 0xDDEF4444.toInt()
        private const val COLOR_BUSY = 0xDD6B6B6B.toInt()
        private const val COLOR_RETRY = 0xDDF59E0B.toInt()
        private const val COLOR_CANCEL = 0xDD3A3A3C.toInt()
        private const val COLOR_FEEDBACK_BG = 0xEE1C1C1E.toInt()
        private const val COLOR_RING = 0xFFE8EAED.toInt()
    }

    private enum class State { IDLE, RECORDING, TRANSCRIBING, RETRY_READY }
    private enum class TouchTarget { NONE, PRIMARY, CANCEL }

    private var state = State.IDLE
    private var overlayView: FrameLayout? = null
    private var primaryTouchView: FrameLayout? = null
    private var cancelTouchView: FrameLayout? = null
    private var button: ImageView? = null
    private var cancelButton: ImageView? = null
    private var spinner: ProgressBar? = null
    private var equalizerView: EqualizerView? = null
    private var feedbackView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var primaryTouchLayoutParams: WindowManager.LayoutParams? = null
    private var cancelTouchLayoutParams: WindowManager.LayoutParams? = null
    private var feedbackLayoutParams: WindowManager.LayoutParams? = null
    private var cancelTouchWindowAdded = false
    private var dragStartVisualX = 0
    private var dragStartVisualY = 0
    private var dragStartRawX = 0f
    private var dragStartRawY = 0f
    private var activeTouchTarget = TouchTarget.NONE
    private var audioRecord: AudioRecord? = null
    private var pcmStream: ByteArrayOutputStream? = null
    private var retryPcm: ByteArray? = null
    private var retryReason: String? = null
    private var activeTraceId: String = ""
    private var recordingStartedAtMs: Long = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val refreshOverlayVisibility = Runnable { updateOverlayVisibility() }
    private val pollOverlayVisibility = object : Runnable {
        override fun run() {
            updateOverlayVisibility()
            handler.postDelayed(this, OVERLAY_WATCHDOG_DELAY_MS)
        }
    }
    private val hideFeedback = Runnable {
        feedbackView?.animate()?.alpha(0f)?.setDuration(180)?.withEndAction {
            feedbackView?.visibility = View.GONE
        }?.start()
    }
    private var screenReceiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                cancelRecording("screen_off")
            }
        }
    }

    // Local transcription engine (loaded lazily)
    private var localTranscriber: LocalTranscriber? = null

    private val dp get() = resources.displayMetrics.density
    private val screenBounds: Rect
        get() = (getSystemService(WINDOW_SERVICE) as WindowManager).currentWindowMetrics.bounds
    private val screenW get() = screenBounds.width()
    private val screenH get() = screenBounds.height()

    override fun onServiceConnected() {
        instance = this
        registerScreenReceiver()
        enableInteractiveWindowEvents()
        handler.removeCallbacks(pollOverlayVisibility)
        handler.post(pollOverlayVisibility)
        scheduleOverlayVisibilityRefresh(0)
        // Try to load local model in background
        thread { initLocalModel() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        scheduleOverlayVisibilityRefresh()
    }
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        handler.removeCallbacks(refreshOverlayVisibility)
        handler.removeCallbacks(pollOverlayVisibility)
        unregisterScreenReceiver()
        cancelRecording("service_destroy")
        removeOverlay()
        super.onDestroy()
    }

    private fun initLocalModel() {
        val modelName = prefs().getString("model_name", "") ?: ""
        if (modelName.isBlank()) {
            // Auto-detect first available model
            val models = LocalTranscriber.availableModels(this)
            if (models.isNotEmpty()) {
                Log.i(TAG, "Auto-detected model: ${models.first()}")
                localTranscriber = LocalTranscriber.create(this, models.first())
            }
        } else {
            localTranscriber = LocalTranscriber.create(this, modelName)
        }
        if (localTranscriber != null) {
            Log.i(TAG, "Local transcription ready")
        } else {
            Log.i(TAG, "No local model found, will use API")
        }
    }

    /** Reload local model (called from MainActivity when settings change) */
    fun reloadModel() { thread { initLocalModel() } }

    // --- Overlay ---

    private fun enableInteractiveWindowEvents() {
        val info = serviceInfo
        info.eventTypes = AccessibilityEvent.TYPE_VIEW_FOCUSED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        serviceInfo = info
    }

    private fun scheduleOverlayVisibilityRefresh(delayMs: Long = OVERLAY_REFRESH_DELAY_MS) {
        handler.removeCallbacks(refreshOverlayVisibility)
        handler.postDelayed(refreshOverlayVisibility, delayMs)
    }

    private fun updateOverlayVisibility() {
        val keyboardVisible = isInputMethodVisible()
        val homeVisible = isHomeScreenForeground()
        if (state == State.RETRY_READY && (!keyboardVisible || homeVisible)) {
            cancelRetry("keyboard_hidden")
            return
        }

        val shouldShow = state == State.RECORDING ||
            state == State.TRANSCRIBING ||
            (keyboardVisible && !homeVisible)
        if (shouldShow) showOverlay() else removeOverlay()
    }

    private fun isInputMethodVisible(): Boolean =
        windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true

    private fun isHomeScreenForeground(): Boolean =
        windows
            ?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused) }
            ?.any { window ->
                if (isHomeWindowTitle(window.title?.toString().orEmpty())) return@any true

                val root = window.root ?: return@any false
                try {
                    isHomePackage(root.packageName?.toString().orEmpty())
                } finally {
                    root.recycle()
                }
            } == true

    private fun isHomeWindowTitle(title: String): Boolean =
        title == "Home" || title == "Главный экран"

    private fun isHomePackage(packageName: String): Boolean {
        val normalized = packageName.lowercase()
        return normalized.contains("launcher")
    }

    private fun showOverlay() {
        if (overlayView != null) return

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val buttonSize = (BTN_DP * dp).toInt()
        val ringSize = (RING_DP * dp).toInt()
        val pad = (PAD_DP * dp).toInt()
        val margin = (MARGIN_DP * dp).toInt()
        val edgeOffset = (ringSize - buttonSize) / 2

        val busySpinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(COLOR_RING)
            visibility = View.GONE
        }

        val equalizer = EqualizerView(this).apply {
            visibility = View.GONE
        }

        val img = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(pad, pad, pad, pad)
            background = circle(COLOR_IDLE)
        }

        val cancel = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(pad, pad, pad, pad)
            background = circle(COLOR_CANCEL)
            visibility = View.GONE
        }

        val overlay = FrameLayout(this).apply {
            addView(img, FrameLayout.LayoutParams(buttonSize, buttonSize, Gravity.CENTER))
            addView(cancel, FrameLayout.LayoutParams(buttonSize, buttonSize, Gravity.CENTER))
            addView(equalizer, FrameLayout.LayoutParams((26 * dp).toInt(), (26 * dp).toInt(), Gravity.CENTER))
            addView(busySpinner, FrameLayout.LayoutParams((26 * dp).toInt(), (26 * dp).toInt(), Gravity.CENTER))
        }

        val params = WindowManager.LayoutParams(
            ringSize, ringSize,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).configureOverlayWindowLayout().apply {
            gravity = Gravity.TOP or Gravity.START
            setTitle("Phone Whisper visual overlay")
            val savedOrigin = savedOverlayVisualOrigin()
            x = savedOrigin?.x ?: (screenW - ringSize - margin + edgeOffset)
            y = savedOrigin?.y ?: (screenH / 2 - ringSize / 2)
        }
        clampVisualParamsForState(params)

        val primaryTouch = FrameLayout(this).apply {
            setOnTouchListener { _, ev -> handleOverlayTouch(TouchTarget.PRIMARY, ev) }
        }
        val primaryTouchParams = touchWindowLayoutParams(
            visualParams = params,
            size = defaultTouchTargetSize(buttonSize, ringSize),
            centerOffsetX = 0
        )

        val feedback = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            background = pill(COLOR_FEEDBACK_BG)
            alpha = 0f
            visibility = View.GONE
        }

        val feedbackParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).configureOverlayWindowLayout().apply {
            gravity = Gravity.TOP or Gravity.START
            setTitle("Phone Whisper feedback")
        }
        positionFeedback(feedbackParams, params)

        wm.addView(overlay, params)
        wm.addView(primaryTouch, primaryTouchParams)
        wm.addView(feedback, feedbackParams)
        overlayView = overlay
        primaryTouchView = primaryTouch
        button = img
        cancelButton = cancel
        spinner = busySpinner
        equalizerView = equalizer
        feedbackView = feedback
        layoutParams = params
        primaryTouchLayoutParams = primaryTouchParams
        feedbackLayoutParams = feedbackParams
        applyVisualState()
    }

    private fun removeOverlay() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        removeCancelTouchWindow(wm)
        primaryTouchView?.let {
            wm.removeView(it)
            primaryTouchView = null
        }
        overlayView?.let {
            wm.removeView(it)
            overlayView = null
        }
        feedbackView?.let {
            wm.removeView(it)
            feedbackView = null
        }
        button = null
        cancelButton = null
        spinner = null
        equalizerView = null
        layoutParams = null
        primaryTouchLayoutParams = null
        cancelTouchLayoutParams = null
        feedbackLayoutParams = null
        if (state == State.RETRY_READY) {
            clearRetry()
            state = State.IDLE
        }
    }

    private fun handleOverlayTouch(target: TouchTarget, ev: MotionEvent): Boolean {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = layoutParams ?: return false
        val visualSize = (RING_DP * dp).toInt()

        when (ev.action) {
            MotionEvent.ACTION_DOWN -> {
                activeTouchTarget = target
                dragStartVisualX = params.x
                dragStartVisualY = params.y
                dragStartRawX = ev.rawX
                dragStartRawY = ev.rawY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeTouchTarget == TouchTarget.NONE) return false

                params.x = dragStartVisualX + (ev.rawX - dragStartRawX).toInt()
                params.y = dragStartVisualY + (ev.rawY - dragStartRawY).toInt()
                updateOverlayWindowLayouts(wm)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (activeTouchTarget == TouchTarget.NONE) return false

                val handledTarget = activeTouchTarget
                val moved = abs(ev.rawX - dragStartRawX) + abs(ev.rawY - dragStartRawY)
                if (moved < TAP_THRESHOLD_DP * dp) {
                    when (handledTarget) {
                        TouchTarget.PRIMARY -> onTap()
                        TouchTarget.CANCEL -> cancelRetry("cancel_button")
                        TouchTarget.NONE -> {}
                    }
                } else {
                    clampVisualParamsForState(params)
                    updateOverlayWindowLayouts(wm)
                    saveOverlayVisualOrigin(params)
                }
                activeTouchTarget = TouchTarget.NONE
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                clampVisualParamsForState(params)
                updateOverlayWindowLayouts(wm)
                activeTouchTarget = TouchTarget.NONE
                return true
            }
        }
        return false
    }

    private fun updateOverlayWindowLayouts(wm: WindowManager) {
        val visualParams = layoutParams ?: return
        clampVisualParamsForState(visualParams)
        overlayView?.let { wm.updateViewLayout(it, visualParams) }
        updateTouchWindowLayouts(wm)
        feedbackLayoutParams?.let { feedbackParams ->
            positionFeedback(feedbackParams, visualParams)
            feedbackView?.let { wm.updateViewLayout(it, feedbackParams) }
        }
    }

    private fun updateTouchWindowLayouts(wm: WindowManager = getSystemService(WINDOW_SERVICE) as WindowManager) {
        val visualParams = layoutParams ?: return
        val visualSize = (RING_DP * dp).toInt()
        val buttonSize = (BTN_DP * dp).toInt()
        val retryOffset = if (state == State.RETRY_READY) (RETRY_BUTTON_OFFSET_DP * dp).toInt() else 0
        val primarySize = primaryTouchTargetSize(buttonSize, visualSize)
        val primaryTouchable = OverlayWindowLayout.isPrimaryTouchable(state == State.TRANSCRIBING)

        val beforeClampX = visualParams.x
        val beforeClampY = visualParams.y
        clampVisualParamsForState(visualParams)
        if (visualParams.x != beforeClampX || visualParams.y != beforeClampY) {
            overlayView?.let { wm.updateViewLayout(it, visualParams) }
            feedbackLayoutParams?.let { feedbackParams ->
                positionFeedback(feedbackParams, visualParams)
                feedbackView?.let { wm.updateViewLayout(it, feedbackParams) }
            }
        }

        primaryTouchLayoutParams?.let { params ->
            copyTouchRect(
                target = params,
                rect = OverlayWindowLayout.touchRect(visualParams.x, visualParams.y, visualSize, primarySize, retryOffset),
                touchable = primaryTouchable
            )
            primaryTouchView?.let { wm.updateViewLayout(it, params) }
        }

        if (state == State.RETRY_READY) {
            ensureCancelTouchWindow(wm)
            cancelTouchLayoutParams?.let { params ->
                copyTouchRect(
                    target = params,
                    rect = OverlayWindowLayout.touchRect(
                        visualParams.x,
                        visualParams.y,
                        visualSize,
                        defaultTouchTargetSize(buttonSize, visualSize),
                        -retryOffset
                    ),
                    touchable = true
                )
                cancelTouchView?.let { wm.updateViewLayout(it, params) }
            }
        } else {
            removeCancelTouchWindow(wm)
        }
    }

    private fun clampVisualParamsForState(params: WindowManager.LayoutParams) {
        val visualSize = (RING_DP * dp).toInt()
        val buttonSize = (BTN_DP * dp).toInt()
        val clamped = OverlayWindowLayout.clampVisualOrigin(
            proposedX = params.x,
            proposedY = params.y,
            screenWidth = screenW,
            screenHeight = screenH,
            visualSize = visualSize,
            touchSpecs = activeTouchSpecs(buttonSize, visualSize)
        )
        params.x = clamped.x
        params.y = clamped.y
    }

    private fun savedOverlayVisualOrigin(): OverlayWindowLayout.Origin? {
        val prefs = prefs()
        if (!prefs.contains(PREF_OVERLAY_VISUAL_X) || !prefs.contains(PREF_OVERLAY_VISUAL_Y)) return null
        return OverlayWindowLayout.Origin(
            x = prefs.getInt(PREF_OVERLAY_VISUAL_X, 0),
            y = prefs.getInt(PREF_OVERLAY_VISUAL_Y, 0)
        )
    }

    private fun saveOverlayVisualOrigin(params: WindowManager.LayoutParams) {
        prefs().edit()
            .putInt(PREF_OVERLAY_VISUAL_X, params.x)
            .putInt(PREF_OVERLAY_VISUAL_Y, params.y)
            .apply()
    }

    private fun activeTouchSpecs(buttonSize: Int, visualSize: Int): List<OverlayWindowLayout.TouchSpec> {
        val retryOffset = (RETRY_BUTTON_OFFSET_DP * dp).toInt()
        val defaultSize = defaultTouchTargetSize(buttonSize, visualSize)
        return when (state) {
            State.RETRY_READY -> listOf(
                OverlayWindowLayout.TouchSpec(centerOffsetX = retryOffset, size = defaultSize),
                OverlayWindowLayout.TouchSpec(centerOffsetX = -retryOffset, size = defaultSize)
            )
            State.TRANSCRIBING -> emptyList()
            else -> listOf(
                OverlayWindowLayout.TouchSpec(
                    centerOffsetX = 0,
                    size = primaryTouchTargetSize(buttonSize, visualSize)
                )
            )
        }
    }

    private fun ensureCancelTouchWindow(wm: WindowManager) {
        if (cancelTouchWindowAdded) return

        val visualParams = layoutParams ?: return
        val visualSize = (RING_DP * dp).toInt()
        val buttonSize = (BTN_DP * dp).toInt()
        val retryOffset = (RETRY_BUTTON_OFFSET_DP * dp).toInt()
        val view = cancelTouchView ?: FrameLayout(this).apply {
            setOnTouchListener { _, ev -> handleOverlayTouch(TouchTarget.CANCEL, ev) }
        }.also { cancelTouchView = it }
        val params = cancelTouchLayoutParams ?: touchWindowLayoutParams(
            visualParams = visualParams,
            size = defaultTouchTargetSize(buttonSize, visualSize),
            centerOffsetX = -retryOffset
        ).also { cancelTouchLayoutParams = it }

        wm.addView(view, params)
        cancelTouchWindowAdded = true
    }

    private fun removeCancelTouchWindow(wm: WindowManager) {
        if (!cancelTouchWindowAdded) return
        cancelTouchView?.let { wm.removeView(it) }
        cancelTouchWindowAdded = false
    }

    private fun touchWindowLayoutParams(
        visualParams: WindowManager.LayoutParams,
        size: Int,
        centerOffsetX: Int
    ): WindowManager.LayoutParams {
        val visualSize = (RING_DP * dp).toInt()
        val rect = OverlayWindowLayout.touchRect(visualParams.x, visualParams.y, visualSize, size, centerOffsetX)
        return WindowManager.LayoutParams(
            rect.size,
            rect.size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).configureOverlayWindowLayout().apply {
            gravity = Gravity.TOP or Gravity.START
            setTitle("Phone Whisper touch target")
            x = rect.x
            y = rect.y
        }
    }

    private fun WindowManager.LayoutParams.configureOverlayWindowLayout(): WindowManager.LayoutParams =
        apply {
            flags = flags or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
            setFitInsetsSides(0)
        }

    private fun copyTouchRect(
        target: WindowManager.LayoutParams,
        rect: OverlayWindowLayout.Rect,
        touchable: Boolean
    ) {
        target.x = rect.x
        target.y = rect.y
        target.width = rect.size
        target.height = rect.size
        target.flags = if (touchable) {
            target.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            target.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
    }

    private fun defaultTouchTargetSize(buttonSize: Int, visualSize: Int): Int =
        OverlayWindowLayout.touchSize(
            buttonSize = buttonSize,
            tolerance = (HIT_TOLERANCE_DP * dp).toInt(),
            minimumTouchSize = (MIN_TOUCH_TARGET_DP * dp).toInt(),
            visualButtonSize = buttonSize,
            maximumTouchSize = visualSize
        )

    private fun primaryTouchTargetSize(buttonSize: Int, visualSize: Int): Int {
        val visualButtonSize = if (state == State.RECORDING) {
            minOf(visualSize, (buttonSize * RECORDING_MAX_SCALE).toInt())
        } else {
            buttonSize
        }
        return OverlayWindowLayout.touchSize(
            buttonSize = buttonSize,
            tolerance = (HIT_TOLERANCE_DP * dp).toInt(),
            minimumTouchSize = (MIN_TOUCH_TARGET_DP * dp).toInt(),
            visualButtonSize = visualButtonSize,
            maximumTouchSize = visualSize
        )
    }

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL; setColor(color)
    }

    private fun pill(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 16 * dp
        setColor(color)
    }

    private fun applyVisualState() {
        handler.post {
            when (state) {
                State.IDLE -> showIdleVisual()
                State.RECORDING -> showRecordingVisual()
                State.TRANSCRIBING -> showBusyVisual()
                State.RETRY_READY -> showRetryVisual()
            }
            updateTouchWindowLayouts()
        }
    }

    private fun showIdleVisual() {
        equalizerView?.visibility = View.GONE
        equalizerView?.reset()
        spinner?.visibility = View.GONE
        cancelButton?.visibility = View.GONE
        cancelButton?.translationX = 0f
        button?.setImageResource(R.drawable.ic_mic)
        button?.background = circle(COLOR_IDLE)
        button?.translationX = 0f
        button?.scaleX = 1f
        button?.scaleY = 1f
        button?.alpha = 1f
    }

    private fun showRecordingVisual() {
        spinner?.visibility = View.GONE
        cancelButton?.visibility = View.GONE
        cancelButton?.translationX = 0f
        equalizerView?.visibility = View.VISIBLE
        button?.setImageDrawable(null)
        button?.background = circle(COLOR_RECORDING)
        button?.translationX = 0f
        button?.alpha = 1f
    }

    private fun showBusyVisual() {
        equalizerView?.visibility = View.GONE
        equalizerView?.reset()
        cancelButton?.visibility = View.GONE
        cancelButton?.translationX = 0f
        button?.setImageDrawable(null)
        button?.background = circle(COLOR_BUSY)
        button?.translationX = 0f
        button?.scaleX = 1f
        button?.scaleY = 1f
        spinner?.visibility = View.VISIBLE
    }

    private fun showRetryVisual() {
        equalizerView?.visibility = View.GONE
        equalizerView?.reset()
        spinner?.visibility = View.GONE
        cancelButton?.visibility = View.VISIBLE
        cancelButton?.translationX = -(RETRY_BUTTON_OFFSET_DP * dp)
        cancelButton?.scaleX = 1f
        cancelButton?.scaleY = 1f
        cancelButton?.alpha = 1f
        button?.setImageResource(R.drawable.ic_retry)
        button?.background = circle(COLOR_RETRY)
        button?.translationX = RETRY_BUTTON_OFFSET_DP * dp
        button?.scaleX = 1f
        button?.scaleY = 1f
        button?.alpha = 1f
    }

    private fun positionFeedback(
        feedbackParams: WindowManager.LayoutParams,
        bubbleParams: WindowManager.LayoutParams
    ) {
        val margin = (MARGIN_DP * dp).toInt()
        val offset = (FEEDBACK_OFFSET_DP * dp).toInt()
        feedbackParams.x = maxOf(margin, bubbleParams.x - offset)
        feedbackParams.y = maxOf(margin, bubbleParams.y - margin)
    }

    private fun showFeedback(text: String, durationMs: Long = 2000) {
        handler.post {
            val view = feedbackView ?: return@post
            val bubbleParams = layoutParams ?: return@post
            val feedbackParams = feedbackLayoutParams ?: return@post
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager

            view.text = text
            positionFeedback(feedbackParams, bubbleParams)
            wm.updateViewLayout(view, feedbackParams)

            handler.removeCallbacks(hideFeedback)
            view.animate().cancel()
            view.visibility = View.VISIBLE
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(120).start()
            handler.postDelayed(hideFeedback, durationMs)
        }
    }

    private fun stopPulse() {
        button?.animate()?.cancel()
        button?.alpha = 1f
    }

    private fun updateAudioLevel(buffer: ByteArray, byteCount: Int) {
        var sum = 0.0
        var samples = 0
        var i = 0
        while (i + 1 < byteCount) {
            val lo = buffer[i].toInt() and 0xFF
            val hi = buffer[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toInt()
            sum += sample * sample.toDouble()
            samples++
            i += 2
        }
        if (samples == 0) return

        val rms = kotlin.math.sqrt(sum / samples) / 32768.0
        val level = ((rms * 8.5).coerceIn(0.02, 1.0)).toFloat()
        handler.post {
            if (state == State.RECORDING) {
                equalizerView?.setLevel(level)
                val scale = 1f + level * 1.40f
                button?.scaleX = scale
                button?.scaleY = scale
            }
        }
    }

    private fun registerScreenReceiver() {
        if (!screenReceiverRegistered) {
            registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: IllegalArgumentException) {
            // Receiver can already be gone if Android tears down the service process.
        }
        screenReceiverRegistered = false
    }

    // --- State machine ---

    private fun onTap() {
        when (state) {
            State.IDLE -> startRecording()
            State.RECORDING -> stopAndTranscribe()
            State.TRANSCRIBING -> {}
            State.RETRY_READY -> retryLastRecording()
        }
    }

    private fun startRecording() {
        clearRetry()
        val traceId = newTraceId()
        activeTraceId = traceId
        trace(traceId, "record_start_requested")
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            trace(traceId, "record_start_rejected", "missing_audio_permission")
            toast("Grant audio permission in Phone Whisper app"); return
        }

        val bufSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        trace(traceId, "audio_buffer_size", "bytes=$bufSize")
        audioRecord = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize
            )
        } catch (e: SecurityException) {
            trace(traceId, "record_start_security_error", e.message ?: "denied")
            toast("Audio permission denied"); return
        }

        pcmStream = ByteArrayOutputStream()
        audioRecord!!.startRecording()
        recordingStartedAtMs = SystemClock.elapsedRealtime()
        state = State.RECORDING
        scheduleOverlayVisibilityRefresh(0)
        applyVisualState()
        trace(traceId, "record_started")

        thread {
            val buf = ByteArray(bufSize)
            while (state == State.RECORDING) {
                val n = audioRecord?.read(buf, 0, buf.size) ?: break
                if (n > 0) {
                    pcmStream?.write(buf, 0, n)
                    updateAudioLevel(buf, n)
                }
            }
        }
    }

    private fun stopAndTranscribe() {
        val traceId = activeTraceId.ifBlank { newTraceId().also { activeTraceId = it } }
        val recordDurationMs = if (recordingStartedAtMs > 0) SystemClock.elapsedRealtime() - recordingStartedAtMs else 0L
        trace(traceId, "record_stop_requested", "recordDurationMs=$recordDurationMs")
        state = State.TRANSCRIBING
        scheduleOverlayVisibilityRefresh(0)
        stopPulse()
        applyVisualState()

        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null

        val pcm = pcmStream?.toByteArray() ?: ByteArray(0)
        pcmStream = null
        trace(traceId, "record_stopped", "pcmBytes=${pcm.size} recordDurationMs=$recordDurationMs")

        if (pcm.isEmpty()) { reset("No audio captured"); return }

        val useLocal = prefs().getBoolean("use_local", true)
        val local = localTranscriber
        trace(traceId, "transcription_route", "useLocal=$useLocal hasLocal=${local != null}")

        if (useLocal && local != null) {
            transcribeLocal(pcm, local, traceId)
        } else {
            transcribeApi(pcm, traceId)
        }
    }

    private fun transcribeLocal(pcm: ByteArray, transcriber: LocalTranscriber, traceId: String) {
        thread {
            try {
                trace(traceId, "local_prepare_start", "pcmBytes=${pcm.size}")
                // Convert 16-bit PCM bytes to float samples
                val samples = FloatArray(pcm.size / 2)
                for (i in samples.indices) {
                    val lo = pcm[i * 2].toInt() and 0xFF
                    val hi = pcm[i * 2 + 1].toInt()
                    samples[i] = ((hi shl 8) or lo).toShort().toFloat() / 32768f
                }
                trace(traceId, "local_prepare_end", "samples=${samples.size}")

                val t0 = System.currentTimeMillis()
                val text = transcriber.transcribe(samples, SAMPLE_RATE)
                val ms = System.currentTimeMillis() - t0
                trace(traceId, "local_transcribe_end", "elapsedMs=$ms audioSeconds=${samples.size / SAMPLE_RATE}")

                handleTranscriptionResult(text, traceId)
            } catch (e: Exception) {
                trace(traceId, "local_transcribe_failed", e.message ?: "unknown")
                Log.e(TAG, "trace=$traceId Local transcription failed", e)
                handler.post {
                    enterRetry(pcm, ErrorMessages.local(e.message), traceId)
                }
            }
        }
    }

    private fun transcribeApi(pcm: ByteArray, traceId: String) {
        val provider = TranscriberClient.Provider.fromPref(prefs().getString("transcription_provider", ""))
        val options = when (provider) {
            TranscriberClient.Provider.OPENAI_COMPATIBLE -> TranscriberClient.Options(
                provider = provider,
                apiKey = prefs().getString("api_key", "") ?: "",
                baseUrl = prefs().getString("transcription_base_url", "") ?: ""
            )
            TranscriberClient.Provider.ELEVENLABS_SCRIBE_V2 -> TranscriberClient.Options(
                provider = provider,
                apiKey = prefs().getString("elevenlabs_api_key", "") ?: "",
                languageCode = prefs().getString("elevenlabs_language_code", "") ?: "",
                noVerbatim = prefs().getBoolean("elevenlabs_no_verbatim", true)
            )
        }

        if (options.provider == TranscriberClient.Provider.OPENAI_COMPATIBLE &&
            options.apiKey.isBlank() &&
            options.baseUrl.isBlank()
        ) {
            trace(traceId, "api_transcribe_rejected", "provider=${options.provider.prefValue} missing_api_key_and_url")
            reset("Set API key or transcription URL in Phone Whisper app")
            return
        }

        if (options.provider == TranscriberClient.Provider.ELEVENLABS_SCRIBE_V2 && options.apiKey.isBlank()) {
            trace(traceId, "api_transcribe_rejected", "provider=${options.provider.prefValue} missing_api_key")
            reset("Set ElevenLabs API key in Phone Whisper app")
            return
        }

        trace(traceId, "api_transcribe_start", "provider=${options.provider.prefValue} pcmBytes=${pcm.size} hasToken=${options.apiKey.isNotBlank()}")
        TranscriberClient.transcribe(pcm, options, traceId) { result ->
            trace(traceId, "api_transcribe_callback", "status=${result.statusCode} elapsedMs=${result.elapsedMs} hasText=${!result.text.isNullOrBlank()} error=${result.error ?: ""}")
            if (result.text != null && result.text.isNotBlank()) {
                handleTranscriptionResult(result.text, traceId)
            } else {
                handler.post {
                    val message = ErrorMessages.transcription(result.error, result.statusCode)
                    trace(traceId, "api_transcribe_failed_user_message", message)
                    if (TranscriptionFailurePolicy.isRetryable(result.error, result.statusCode)) {
                        enterRetry(pcm, message, traceId)
                    } else {
                        reset(message)
                    }
                }
            }
        }
    }

    private fun cancelRecording(reason: String) {
        if (state != State.RECORDING) return

        val traceId = activeTraceId.ifBlank { newTraceId().also { activeTraceId = it } }
        val recordDurationMs = if (recordingStartedAtMs > 0) SystemClock.elapsedRealtime() - recordingStartedAtMs else 0L
        trace(traceId, "record_cancelled", "reason=$reason recordDurationMs=$recordDurationMs")

        state = State.IDLE
        try {
            audioRecord?.stop()
        } catch (_: IllegalStateException) {
        }
        audioRecord?.release()
        audioRecord = null
        pcmStream = null
        recordingStartedAtMs = 0L
        stopPulse()
        clearRetry()
        scheduleOverlayVisibilityRefresh(0)
        applyVisualState()
    }

    private fun handleTranscriptionResult(text: String?, traceId: String = activeTraceId) {
        trace(traceId, "transcription_result_received", "chars=${text?.length ?: 0}")
        if (text.isNullOrBlank()) {
            handler.post {
                toast("No speech detected")
                state = State.IDLE
                scheduleOverlayVisibilityRefresh(0)
                applyVisualState()
            }
            return
        }

        clearRetry()
        val usePostProcessing = prefs().getBoolean("use_post_processing", false)
        val apiKey = prefs().getString("api_key", "") ?: ""

        if (usePostProcessing) {
            if (apiKey.isBlank()) {
                handler.post {
                    toast("Post-processing needs API key. Using raw text.")
                    trace(traceId, "postprocess_skipped", "missing_api_key")
                    injectText(text, traceId = traceId)
                    state = State.IDLE
                    scheduleOverlayVisibilityRefresh(0)
                    applyVisualState()
                }
                return
            }

            val prompt = prefs().getString("post_processing_prompt", PostProcessor.DEFAULT_PROMPT) ?: PostProcessor.DEFAULT_PROMPT
            trace(traceId, "postprocess_start", "promptChars=${prompt.length}")
            
            PostProcessor.process(text, prompt, apiKey) { result ->
                handler.post {
                    if (result.text != null && result.text.isNotBlank()) {
                        trace(traceId, "postprocess_success", "chars=${result.text.length}")
                        injectText(result.text, traceId = traceId)
                    } else {
                        trace(traceId, "postprocess_failed", result.error ?: "empty")
                        injectText(text, feedback = "Cleanup failed - raw text used", feedbackDurationMs = 3000, traceId = traceId)
                    }
                    state = State.IDLE
                    scheduleOverlayVisibilityRefresh(0)
                    applyVisualState()
                }
            }
        } else {
            handler.post {
                injectText(text, traceId = traceId)
                state = State.IDLE
                scheduleOverlayVisibilityRefresh(0)
                applyVisualState()
            }
        }
    }

    private fun reset(msg: String) {
        toast(msg)
        state = State.IDLE
        scheduleOverlayVisibilityRefresh(0)
        applyVisualState()
    }

    private fun enterRetry(pcm: ByteArray, message: String, traceId: String) {
        retryPcm = pcm
        retryReason = message
        state = State.RETRY_READY
        scheduleOverlayVisibilityRefresh(0)
        applyVisualState()
        showFeedback("$message. Tap retry", 3500)
        trace(traceId, "retry_ready", "pcmBytes=${pcm.size} reason=$message")
    }

    private fun cancelRetry(reason: String) {
        if (state != State.RETRY_READY) return
        trace(activeTraceId.ifBlank { "unknown" }, "retry_cancelled", "reason=$reason")
        clearRetry()
        state = State.IDLE
        scheduleOverlayVisibilityRefresh(0)
        applyVisualState()
    }

    private fun retryLastRecording() {
        val pcm = retryPcm
        if (pcm == null || pcm.isEmpty()) {
            reset("Nothing to retry")
            return
        }

        val traceId = newTraceId()
        activeTraceId = traceId
        state = State.TRANSCRIBING
        scheduleOverlayVisibilityRefresh(0)
        applyVisualState()
        showFeedback("Retrying...", 1200)
        trace(traceId, "retry_start", "pcmBytes=${pcm.size} previousReason=${retryReason.orEmpty()}")

        val useLocal = prefs().getBoolean("use_local", true)
        val local = localTranscriber
        if (useLocal && local != null) {
            transcribeLocal(pcm, local, traceId)
        } else {
            transcribeApi(pcm, traceId)
        }
    }

    private fun clearRetry() {
        retryPcm = null
        retryReason = null
    }

    // --- Text injection ---

    private fun injectText(
        text: String,
        feedback: String? = null,
        feedbackDurationMs: Long = 2000,
        traceId: String = activeTraceId
    ) {
        val copyToClipboard = prefs().getBoolean("copy_transcript_to_clipboard", false)
        trace(traceId, "inject_start", "chars=${text.length} copyToClipboard=$copyToClipboard")
        if (copyToClipboard) {
            val clip = ClipData.newPlainText("phonewhisper", text)
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
            trace(traceId, "clipboard_set", "chars=${text.length}")
        }

        val candidates = findInjectionCandidates()
        trace(traceId, "inject_candidates", "count=${candidates.size}")

        var injected = false
        try {
            for (candidate in candidates) {
                if (tryInjectIntoNode(candidate, text, allowPaste = copyToClipboard, traceId = traceId)) {
                    injected = true
                    break
                }
            }
        } finally {
            candidates.forEach { it.recycle() }
        }

        val finalFeedback = feedback ?: when {
            copyToClipboard -> "Copied to clipboard"
            !injected -> "Could not insert"
            else -> null
        }
        finalFeedback?.let { showFeedback(it, feedbackDurationMs) }
        trace(traceId, "inject_end", "injected=$injected copyToClipboard=$copyToClipboard")
    }

    private fun findInjectionCandidates(): List<AccessibilityNodeInfo> {
        val candidates = mutableListOf<AccessibilityNodeInfo>()

        rootInActiveWindow?.let { root ->
            Log.i(TAG, "Active root: package=${root.packageName} class=${root.className}")
            collectInjectionCandidates(root, candidates)
            root.recycle()
        }

        windows
            ?.filter { it.isActive || it.isFocused }
            ?.forEach { window ->
                val root = window.root ?: return@forEach
                Log.i(
                    TAG,
                    "Window root: type=${window.type} active=${window.isActive} focused=${window.isFocused} package=${root.packageName} class=${root.className}"
                )
                collectInjectionCandidates(root, candidates)
                root.recycle()
            }

        return candidates.sortedByDescending(::candidateScore)
    }

    private fun collectInjectionCandidates(
        root: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { out += it }
        root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.let { out += it }
        collectPotentialTargets(root, out)
    }

    private fun collectPotentialTargets(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (isPotentialInjectionTarget(node)) {
            out += AccessibilityNodeInfo.obtain(node)
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectPotentialTargets(child, out)
            } finally {
                child.recycle()
            }
        }
    }

    private fun isPotentialInjectionTarget(node: AccessibilityNodeInfo): Boolean {
        val className = node.className?.toString().orEmpty()
        return node.isFocused ||
            node.isEditable ||
            className.contains("EditText") ||
            className.contains("TerminalView") ||
            findCustomPasteAction(node) != null
    }

    private fun candidateScore(node: AccessibilityNodeInfo): Int {
        val className = node.className?.toString().orEmpty()
        var score = 0
        if (findCustomPasteAction(node) != null) score += 100
        if (className.contains("TerminalView")) score += 80
        if (node.isEditable) score += 60
        if (node.isFocused) score += 40
        if (className.contains("EditText")) score += 20
        return score
    }

    private fun tryInjectIntoNode(
        node: AccessibilityNodeInfo,
        text: String,
        allowPaste: Boolean,
        traceId: String
    ): Boolean {
        logNode("Trying node", node, traceId)

        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

        if (allowPaste) {
            findCustomPasteAction(node)?.let { action ->
                val ok = node.performAction(action.id)
                trace(traceId, "inject_custom_paste", "label=${action.label} id=${action.id} ok=$ok")
                if (ok) return true
            }

            val pasteOk = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            trace(traceId, "inject_action_paste", "ok=$pasteOk")
            if (pasteOk) return true
        }

        if (node.isEditable || node.className?.toString()?.contains("EditText") == true) {
            val resolved = editableText(node)
            val current = resolved.text
            resolved.ignoredReason?.let {
                trace(traceId, "inject_existing_text_ignored", "reason=$it")
            }
            val hasSelection = node.textSelectionStart >= 0 &&
                node.textSelectionEnd >= 0 &&
                node.textSelectionStart <= current.length &&
                node.textSelectionEnd <= current.length
            val updated = if (hasSelection && current.isNotEmpty()) {
                val replacementStart = minOf(node.textSelectionStart, node.textSelectionEnd)
                val replacementEnd = maxOf(node.textSelectionStart, node.textSelectionEnd)
                current.replaceRange(replacementStart, replacementEnd, text)
            } else {
                text
            }
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    updated
                )
            }
            val setTextOk = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            trace(traceId, "inject_action_set_text", "ok=$setTextOk currentChars=${current.length} hadSelection=$hasSelection")
            if (setTextOk) return true
        }

        return false
    }

    private fun findCustomPasteAction(node: AccessibilityNodeInfo): AccessibilityNodeInfo.AccessibilityAction? =
        node.actionList.firstOrNull { action ->
            action.label?.toString()?.contains("paste", ignoreCase = true) == true
        }

    private fun editableText(node: AccessibilityNodeInfo): InjectionText.ResolvedText =
        InjectionText.resolveEditableText(
            rawText = node.text?.toString().orEmpty(),
            hintText = node.hintText?.toString().orEmpty(),
            contentDescription = node.contentDescription?.toString().orEmpty(),
            className = node.className?.toString().orEmpty(),
            packageName = node.packageName?.toString().orEmpty(),
            isFocused = node.isFocused,
            selectionStart = node.textSelectionStart,
            selectionEnd = node.textSelectionEnd
        )

    private fun logNode(prefix: String, node: AccessibilityNodeInfo, traceId: String) {
        val actions = node.actionList.joinToString { action ->
            action.label?.toString() ?: action.id.toString()
        }
        Log.i(
            TAG,
            "trace=$traceId $prefix package=${node.packageName} class=${node.className} viewId=${node.viewIdResourceName} focused=${node.isFocused} editable=${node.isEditable} selection=${node.textSelectionStart}:${node.textSelectionEnd} text=${node.text} hint=${node.hintText} desc=${node.contentDescription} actions=[$actions]"
        )
    }

    private fun newTraceId(): String = UUID.randomUUID().toString().take(8)

    private fun trace(traceId: String, stage: String, details: String = "") {
        Log.i(TAG, "trace=$traceId stage=$stage $details")
    }

    private fun prefs() = getSharedPreferences("phonewhisper", MODE_PRIVATE)
    private fun toast(msg: String) { handler.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() } }
}

internal object OverlayWindowLayout {
    data class Rect(val x: Int, val y: Int, val size: Int)
    data class Origin(val x: Int, val y: Int)
    data class TouchSpec(val centerOffsetX: Int, val size: Int)

    fun touchRect(
        visualX: Int,
        visualY: Int,
        visualSize: Int,
        touchSize: Int,
        centerOffsetX: Int
    ): Rect {
        val centerX = visualX + visualSize / 2 + centerOffsetX
        val centerY = visualY + visualSize / 2
        return Rect(
            x = centerX - touchSize / 2,
            y = centerY - touchSize / 2,
            size = touchSize
        )
    }

    fun touchSize(
        buttonSize: Int,
        tolerance: Int,
        minimumTouchSize: Int,
        visualButtonSize: Int,
        maximumTouchSize: Int
    ): Int = minOf(
        maximumTouchSize,
        max(max(buttonSize + tolerance * 2, minimumTouchSize), visualButtonSize)
    )

    fun clampVisualOrigin(
        proposedX: Int,
        proposedY: Int,
        screenWidth: Int,
        screenHeight: Int,
        visualSize: Int,
        touchSpecs: List<TouchSpec>
    ): Origin {
        if (touchSpecs.isEmpty()) return Origin(proposedX, proposedY)

        var minX = Int.MIN_VALUE
        var maxX = Int.MAX_VALUE
        var minY = Int.MIN_VALUE
        var maxY = Int.MAX_VALUE

        touchSpecs.forEach { spec ->
            minX = max(minX, -visualSize / 2 - spec.centerOffsetX + spec.size / 2)
            maxX = minOf(maxX, screenWidth - visualSize / 2 - spec.centerOffsetX - spec.size / 2)
            minY = max(minY, -visualSize / 2 + spec.size / 2)
            maxY = minOf(maxY, screenHeight - visualSize / 2 - spec.size / 2)
        }

        return Origin(
            x = proposedX.coerceBetween(minX, maxX),
            y = proposedY.coerceBetween(minY, maxY)
        )
    }

    fun dragReleaseVisualOrigin(
        proposedX: Int,
        proposedY: Int,
        screenWidth: Int,
        screenHeight: Int,
        visualSize: Int
    ): Origin = clampVisualOrigin(
        proposedX = proposedX,
        proposedY = proposedY,
        screenWidth = screenWidth,
        screenHeight = screenHeight,
        visualSize = visualSize,
        touchSpecs = emptyList()
    )

    fun isPrimaryTouchable(isTranscribing: Boolean): Boolean = !isTranscribing

    private fun Int.coerceBetween(minimum: Int, maximum: Int): Int {
        if (minimum > maximum) return (minimum + maximum) / 2
        return coerceIn(minimum, maximum)
    }
}
