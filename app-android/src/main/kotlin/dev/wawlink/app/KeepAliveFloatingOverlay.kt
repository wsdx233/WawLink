package dev.wawlink.app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import dev.wawlink.protocol.AgentAppearance
import dev.wawlink.ui.AgentColorScheme
import dev.wawlink.ui.agentContainerContentColor
import dev.wawlink.ui.resolveAgentColorScheme
import dev.wawlink.ui.resources.Res
import java.io.File
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manages the Android TYPE_APPLICATION_OVERLAY keep-alive window in either invisible 1x1
 * transparent mode or interactive Material 3 floating status-ball mode.
 */
internal class KeepAliveFloatingOverlay(
    private val context: Context,
    private val coordinator: AppCoordinator,
    private val scope: CoroutineScope,
    serviceStartedAtMs: Long,
    private val isHostInForeground: () -> Boolean,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val tracker = KeepAliveWorkTracker(serviceStartedAtMs, isHostInForeground())
    private var attachedView: View? = null
    private var attachedParams: WindowManager.LayoutParams? = null
    private var ballView: FloatingBallCircleView? = null
    private var observerJob: Job? = null
    private var tickerJob: Job? = null
    private var fontJob: Job? = null
    private var snapAnimator: ValueAnimator? = null
    private var screenReceiverRegistered = false
    private var screenInteractive = true
    private var lastSnapshot: KeepAliveWorkSnapshot? = null

    var attachedMode: KeepAliveFloatingWindowMode? = null
        private set
    val isAttached: Boolean
        get() = attachedView != null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> setScreenInteractive(false)
                Intent.ACTION_SCREEN_ON -> setScreenInteractive(true)
            }
        }
    }

    fun show(mode: KeepAliveFloatingWindowMode) {
        if (isAttached && attachedMode == mode) return
        if (isAttached) detach()
        when (mode) {
            KeepAliveFloatingWindowMode.TRANSPARENT -> attachTransparent()
            KeepAliveFloatingWindowMode.BALL -> attachBall()
        }
    }

    fun detach() {
        observerJob?.cancel()
        observerJob = null
        tickerJob?.cancel()
        tickerJob = null
        fontJob?.cancel()
        fontJob = null
        snapAnimator?.cancel()
        snapAnimator = null
        unregisterScreenReceiver()
        ballView?.stopAnimations()
        ballView = null
        lastSnapshot = null
        val view = attachedView
        attachedView = null
        attachedParams = null
        attachedMode = null
        if (view != null) {
            runCatching { windowManager.removeViewImmediate(view) }
                .onFailure { runCatching { windowManager.removeView(view) } }
        }
    }

    fun onHostForegroundChanged(inForeground: Boolean) {
        tracker.setForeground(inForeground)
        if (attachedMode == KeepAliveFloatingWindowMode.BALL) {
            refreshBallState()
        }
    }

    fun onConfigurationChanged() {
        if (attachedMode != KeepAliveFloatingWindowMode.BALL) return
        val view = attachedView ?: return
        val params = attachedParams ?: return
        snapAnimator?.cancel()
        snapAnimator = null
        val bounds = safeDisplayBounds(params.width)
        val (nextX, nextY) = computeAnchoredPosition(bounds, params.width)
        params.x = nextX
        params.y = nextY
        safeUpdateLayout(view, params)
        ballView?.updateTheme(resolveAgentColorScheme(context, coordinator.appearance.value), coordinator.appearance.value.darkTheme)
    }

    private fun attachTransparent() {
        val view = View(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // Keep alpha non-zero so WindowManager retains a visible surface while remaining
            // completely invisible and well below Android 12's touch-obscuring threshold.
            alpha = 0.01f
            title = "WawLinkKeepAliveTransparent"
        }
        windowManager.addView(view, params)
        attachedView = view
        attachedParams = params
        attachedMode = KeepAliveFloatingWindowMode.TRANSPARENT
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachBall() {
        val ballSizePx = dp(BALL_DIAMETER_DP).roundToInt()
        val shadowPaddingPx = dp(SHADOW_PADDING_DP).roundToInt()
        val windowSizePx = ballSizePx + shadowPaddingPx * 2
        val bounds = safeDisplayBounds(windowSizePx)
        val (initialX, initialY) = computeAnchoredPosition(bounds, windowSizePx)

        val circle = FloatingBallCircleView(context)
        val container = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            addView(
                circle,
                FrameLayout.LayoutParams(ballSizePx, ballSizePx, Gravity.CENTER),
            )
        }

        val params = WindowManager.LayoutParams(
            windowSizePx,
            windowSizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
            alpha = 1f
            title = "WawLinkKeepAliveBall"
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        circle.setOnTouchListener { view, event ->
            val currentParams = attachedParams ?: return@setOnTouchListener false
            val rootView = attachedView ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    snapAnimator = null
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = currentParams.x
                    startY = currentParams.y
                    dragging = false
                    circle.animatePress(pressed = true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        dragging = true
                    }
                    if (dragging) {
                        val activeBounds = safeDisplayBounds(currentParams.width)
                        currentParams.x = (startX + dx).roundToInt()
                            .coerceIn(activeBounds.left, (activeBounds.right - currentParams.width).coerceAtLeast(activeBounds.left))
                        currentParams.y = (startY + dy).roundToInt()
                            .coerceIn(activeBounds.top, (activeBounds.bottom - currentParams.height).coerceAtLeast(activeBounds.top))
                        safeUpdateLayout(rootView, currentParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    circle.animatePress(pressed = false)
                    if (dragging) {
                        snapToNearestEdge(rootView, currentParams)
                    } else {
                        view.performClick()
                        openAppFromBall()
                    }
                    dragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    circle.animatePress(pressed = false)
                    if (dragging) {
                        snapToNearestEdge(rootView, currentParams)
                    }
                    dragging = false
                    true
                }
                else -> false
            }
        }

        val appearance = coordinator.appearance.value
        circle.updateTheme(resolveAgentColorScheme(context, appearance), appearance.darkTheme)
        cachedSymbolTypeface?.let(circle::setSymbolTypeface)

        windowManager.addView(container, params)
        attachedView = container
        attachedParams = params
        attachedMode = KeepAliveFloatingWindowMode.BALL
        ballView = circle

        screenInteractive = context.getSystemService(PowerManager::class.java)?.isInteractive != false
        circle.setScreenInteractive(screenInteractive)
        registerScreenReceiver()
        loadSymbolTypefaceAsync(circle)
        refreshBallState()
        startBallObservers()
        circle.animateEntrance()
    }

    private fun startBallObservers() {
        observerJob?.cancel()
        observerJob = scope.launch {
            combine(
                coordinator.runtime.containers,
                coordinator.runtime.deployments,
                coordinator.sessions,
                coordinator.busy,
                coordinator.appearance,
            ) { _, _, _, _, appearance -> appearance }.collect { appearance ->
                val circle = ballView ?: return@collect
                circle.updateTheme(resolveAgentColorScheme(context, appearance), appearance.darkTheme)
                refreshBallState()
            }
        }
    }

    private fun refreshBallState() {
        val circle = ballView ?: return
        val nowMs = clockMs()
        val snapshot = tracker.snapshot(
            containers = coordinator.runtime.containers.value,
            deployments = coordinator.runtime.deployments.value,
            sessions = coordinator.sessions.value,
            busy = coordinator.busy.value,
            nowMs = nowMs,
        )
        lastSnapshot = snapshot
        circle.updateSnapshot(snapshot)
        scheduleNextTick(snapshot, nowMs)
    }

    private fun scheduleNextTick(snapshot: KeepAliveWorkSnapshot, nowMs: Long) {
        tickerJob?.cancel()
        tickerJob = null
        if (!screenInteractive || attachedMode != KeepAliveFloatingWindowMode.BALL) return
        val delayMs = tracker.nextRefreshDelayMs(snapshot, nowMs) ?: return
        tickerJob = scope.launch {
            delay(delayMs)
            refreshBallState()
        }
    }

    private fun setScreenInteractive(interactive: Boolean) {
        if (screenInteractive == interactive) return
        screenInteractive = interactive
        ballView?.setScreenInteractive(interactive)
        if (!interactive) {
            tickerJob?.cancel()
            tickerJob = null
        } else if (attachedMode == KeepAliveFloatingWindowMode.BALL) {
            refreshBallState()
        }
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching {
            ContextCompat.registerReceiver(context, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        screenReceiverRegistered = false
        runCatching { context.unregisterReceiver(screenReceiver) }
    }

    private fun loadSymbolTypefaceAsync(circle: FloatingBallCircleView) {
        if (cachedSymbolTypeface != null) return
        fontJob?.cancel()
        fontJob = scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = Res.readBytes("font/material_symbols_filled.ttf")
                    val target = File(context.cacheDir, "wawlink-material-symbols-filled.ttf")
                    if (!target.isFile || target.length() != bytes.size.toLong()) {
                        val tmp = File(context.cacheDir, "wawlink-material-symbols-filled.ttf.tmp")
                        tmp.writeBytes(bytes)
                        if (!tmp.renameTo(target)) {
                            target.writeBytes(bytes)
                            tmp.delete()
                        }
                    }
                    Typeface.createFromFile(target)
                }.getOrNull()
            }
            if (loaded != null) {
                cachedSymbolTypeface = loaded
                if (ballView === circle) circle.setSymbolTypeface(loaded)
            }
        }
    }

    private fun openAppFromBall() {
        val targetSession = lastSnapshot?.targetSessionId?.takeUnless { isHostInForeground() }
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (targetSession != null) {
                action = SessionTaskNotifications.OPEN_SESSION
                data = Uri.Builder().scheme("wawlink").authority("session-task").appendPath(targetSession).build()
                putExtra(SessionTaskNotifications.SESSION_ID, targetSession)
            }
        }
        runCatching { context.startActivity(intent) }
    }

    private fun snapToNearestEdge(rootView: View, params: WindowManager.LayoutParams) {
        val bounds = safeDisplayBounds(params.width)
        val minX = bounds.left
        val maxX = (bounds.right - params.width).coerceAtLeast(minX)
        val minY = bounds.top
        val maxY = (bounds.bottom - params.height).coerceAtLeast(minY)
        val centerX = params.x + params.width / 2
        val snapRight = centerX >= (bounds.left + bounds.right) / 2
        val targetX = if (snapRight) maxX else minX
        val targetY = params.y.coerceIn(minY, maxY)
        rememberedRightEdge = snapRight
        rememberedYFraction = if (maxY > minY) {
            ((targetY - minY).toFloat() / (maxY - minY).toFloat()).coerceIn(0f, 1f)
        } else 0.36f

        val startX = params.x
        val startY = params.y
        if (startX == targetX && startY == targetY) return
        snapAnimator?.cancel()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            params.x = targetX
            params.y = targetY
            safeUpdateLayout(rootView, params)
            return
        }
        snapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260L
            interpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
            addUpdateListener { animator ->
                if (attachedView !== rootView || attachedParams !== params) {
                    animator.cancel()
                    return@addUpdateListener
                }
                val fraction = animator.animatedValue as Float
                params.x = (startX + (targetX - startX) * fraction).roundToInt()
                params.y = (startY + (targetY - startY) * fraction).roundToInt()
                safeUpdateLayout(rootView, params)
            }
            start()
        }
    }

    private fun computeAnchoredPosition(bounds: Rect, windowSizePx: Int): Pair<Int, Int> {
        val minX = bounds.left
        val maxX = (bounds.right - windowSizePx).coerceAtLeast(minX)
        val minY = bounds.top
        val maxY = (bounds.bottom - windowSizePx).coerceAtLeast(minY)
        val x = if (rememberedRightEdge) maxX else minX
        val y = (minY + ((maxY - minY) * rememberedYFraction).roundToInt()).coerceIn(minY, maxY)
        return x to y
    }

    private fun safeDisplayBounds(windowSizePx: Int): Rect {
        val marginPx = dp(EDGE_MARGIN_DP).roundToInt()
        val rect = if (Build.VERSION.SDK_INT >= 30) {
            val metrics = windowManager.currentWindowMetrics
            val raw = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            Rect(
                raw.left + insets.left + marginPx,
                raw.top + insets.top + marginPx,
                raw.right - insets.right - marginPx,
                raw.bottom - insets.bottom - marginPx,
            )
        } else {
            val dm = context.resources.displayMetrics
            val statusId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            val topInset = if (statusId > 0) context.resources.getDimensionPixelSize(statusId) else dp(24f).roundToInt()
            val bottomInset = dp(48f).roundToInt()
            Rect(
                marginPx,
                topInset + marginPx,
                dm.widthPixels - marginPx,
                dm.heightPixels - bottomInset - marginPx,
            )
        }
        val right = rect.right.coerceAtLeast(rect.left + windowSizePx)
        val bottom = rect.bottom.coerceAtLeast(rect.top + windowSizePx)
        return Rect(rect.left, rect.top, right, bottom)
    }

    private fun safeUpdateLayout(view: View, params: WindowManager.LayoutParams) {
        if (attachedView !== view) return
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun dp(value: Float): Float = value * context.resources.displayMetrics.density

    companion object {
        private const val BALL_DIAMETER_DP = 68f
        private const val SHADOW_PADDING_DP = 9f
        private const val EDGE_MARGIN_DP = 0f

        @Volatile
        private var cachedSymbolTypeface: Typeface? = null
        private var rememberedRightEdge: Boolean = true
        private var rememberedYFraction: Float = 0.36f
    }
}

private class FloatingBallCircleView(context: Context) : View(context) {
    private data class BallPalette(
        val fill: Int,
        val border: Int,
        val ringTrack: Int,
        val ringAccent: Int,
        val icon: Int,
        val label: Int,
        val duration: Int,
        val strokeWidthDp: Float,
    )

    private val density = context.resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 17f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val durationPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        fontFeatureSettings = "tnum"
    }
    private val ringBounds = RectF()
    private var colors: AgentColorScheme = AgentColorScheme()
    private var darkTheme: Boolean = false
    private var symbolTypeface: Typeface? = null
    private var snapshot: KeepAliveWorkSnapshot = KeepAliveWorkSnapshot(
        kind = KeepAliveWorkKind.STANDBY,
        label = "保活中",
        icon = "shield",
        elapsedSec = 0,
        ticking = true,
    )
    private var screenInteractive = true
    private var spinAngle = 0f
    private var pulsePhase = 1f
    private var statusAnimator: ValueAnimator? = null
    private var activeAnimationMode: Int = ANIM_NONE

    init {
        elevation = 6f * density
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        clipToOutline = true
        isClickable = true
        isFocusable = false
    }

    fun setSymbolTypeface(typeface: Typeface) {
        symbolTypeface = typeface
        iconPaint.typeface = typeface
        invalidate()
    }

    fun updateTheme(scheme: AgentColorScheme, dark: Boolean) {
        colors = scheme
        darkTheme = dark
        invalidate()
    }

    fun updateSnapshot(next: KeepAliveWorkSnapshot) {
        val kindChanged = snapshot.kind != next.kind
        val visualChanged = snapshot.kind != next.kind ||
            snapshot.label != next.label ||
            snapshot.icon != next.icon ||
            snapshot.elapsedSec != next.elapsedSec
        snapshot = next
        contentDescription = "WawLink ${next.label}，持续 ${formatFloatingDuration(next.elapsedSec)}，点击返回应用"
        if (kindChanged) syncStatusAnimator()
        if (visualChanged) invalidate()
    }

    fun setScreenInteractive(interactive: Boolean) {
        if (screenInteractive == interactive) return
        screenInteractive = interactive
        syncStatusAnimator()
    }

    fun animateEntrance() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        alpha = 0f
        scaleX = 0.82f
        scaleY = 0.82f
        animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(220L)
            .setInterpolator(PathInterpolator(0.05f, 0.7f, 0.1f, 1f))
            .start()
    }

    fun animatePress(pressed: Boolean) {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            scaleX = if (pressed) 0.93f else 1f
            scaleY = if (pressed) 0.93f else 1f
            return
        }
        animate()
            .scaleX(if (pressed) 0.93f else 1f)
            .scaleY(if (pressed) 0.93f else 1f)
            .setDuration(if (pressed) 110L else 180L)
            .setInterpolator(if (pressed) PathInterpolator(0.2f, 0f, 0f, 1f) else PathInterpolator(0.05f, 0.7f, 0.1f, 1f))
            .start()
    }

    fun stopAnimations() {
        animate().cancel()
        statusAnimator?.cancel()
        statusAnimator = null
        activeAnimationMode = ANIM_NONE
    }

    private fun syncStatusAnimator() {
        val desired = when {
            !screenInteractive || !ValueAnimator.areAnimatorsEnabled() -> ANIM_NONE
            snapshot.kind == KeepAliveWorkKind.RUNNING ||
                snapshot.kind == KeepAliveWorkKind.DEPLOYING ||
                snapshot.kind == KeepAliveWorkKind.BUSY -> ANIM_SPIN
            snapshot.kind == KeepAliveWorkKind.WAITING_ANSWER ||
                snapshot.kind == KeepAliveWorkKind.WAITING_APPROVAL -> ANIM_PULSE
            else -> ANIM_NONE
        }
        if (desired == activeAnimationMode) return
        statusAnimator?.cancel()
        statusAnimator = null
        activeAnimationMode = desired
        when (desired) {
            ANIM_SPIN -> {
                statusAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
                    duration = 1400L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        spinAngle = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
            ANIM_PULSE -> {
                statusAnimator = ValueAnimator.ofFloat(0.45f, 1f).apply {
                    duration = 1000L
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.REVERSE
                    interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                    addUpdateListener {
                        pulsePhase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
            else -> {
                pulsePhase = 1f
                invalidate()
            }
        }
    }

    override fun onDetachedFromWindow() {
        stopAnimations()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val radius = size * 0.5f
        val palette = resolvePalette()

        fillPaint.color = palette.fill
        canvas.drawCircle(cx, cy, radius, fillPaint)

        val strokePx = palette.strokeWidthDp * density
        val inset = strokePx * 0.5f + 0.5f * density
        ringBounds.set(cx - radius + inset, cy - radius + inset, cx + radius - inset, cy + radius - inset)
        ringPaint.strokeWidth = strokePx

        when (snapshot.kind) {
            KeepAliveWorkKind.RUNNING,
            KeepAliveWorkKind.DEPLOYING,
            KeepAliveWorkKind.BUSY -> {
                ringPaint.color = palette.ringTrack
                canvas.drawOval(ringBounds, ringPaint)
                ringPaint.color = palette.ringAccent
                val sweep = if (activeAnimationMode == ANIM_SPIN) {
                    val radians = Math.toRadians((spinAngle * 2f).toDouble())
                    (78f + 46f * (0.5f + 0.5f * sin(radians).toFloat()))
                } else {
                    110f
                }
                canvas.drawArc(ringBounds, spinAngle - 90f, sweep, false, ringPaint)
            }
            KeepAliveWorkKind.WAITING_ANSWER,
            KeepAliveWorkKind.WAITING_APPROVAL -> {
                ringPaint.color = withAlpha(palette.border, pulsePhase)
                canvas.drawOval(ringBounds, ringPaint)
            }
            else -> {
                ringPaint.color = palette.border
                canvas.drawOval(ringBounds, ringPaint)
            }
        }

        // Top slot: Material Symbols icon (or subtle status indicator dot until font loads)
        val iconCenterY = cy - radius * 0.44f
        val glyph = SYMBOL_GLYPHS[snapshot.icon]
        if (symbolTypeface != null && glyph != null) {
            iconPaint.color = palette.icon
            iconPaint.textSize = 16.5f * density
            val fm = iconPaint.fontMetrics
            canvas.drawText(glyph, cx, iconCenterY - (fm.ascent + fm.descent) * 0.5f, iconPaint)
        } else {
            dotPaint.color = palette.icon
            canvas.drawCircle(cx, iconCenterY, 4.2f * density, dotPaint)
        }

        // Middle slot: concise Chinese work status
        val labelCenterY = cy + radius * 0.05f
        val maxLabelWidth = radius * 1.62f
        labelPaint.color = palette.label
        fitTextSize(labelPaint, snapshot.label, 11.2f * density, 8.5f * density, maxLabelWidth)
        val labelFm = labelPaint.fontMetrics
        canvas.drawText(snapshot.label, cx, labelCenterY - (labelFm.ascent + labelFm.descent) * 0.5f, labelPaint)

        // Bottom slot: tabular elapsed duration
        val durationText = formatFloatingDuration(snapshot.elapsedSec)
        val durationCenterY = cy + radius * 0.47f
        val maxDurationWidth = radius * 1.38f
        durationPaint.color = palette.duration
        fitTextSize(durationPaint, durationText, 10.2f * density, 8.0f * density, maxDurationWidth)
        val durationFm = durationPaint.fontMetrics
        canvas.drawText(durationText, cx, durationCenterY - (durationFm.ascent + durationFm.descent) * 0.5f, durationPaint)
    }

    private fun fitTextSize(paint: Paint, text: String, preferredPx: Float, minPx: Float, maxWidth: Float) {
        paint.textSize = preferredPx
        val measured = paint.measureText(text)
        if (measured > maxWidth && measured > 0f) {
            paint.textSize = (preferredPx * (maxWidth / measured)).coerceAtLeast(minPx)
        }
    }

    private fun resolvePalette(): BallPalette {
        val c = colors
        return when (snapshot.kind) {
            KeepAliveWorkKind.RUNNING -> {
                val onPrimary = c.onPrimary.toArgb()
                BallPalette(
                    fill = c.primary.toArgb(),
                    border = withAlpha(onPrimary, 0.25f),
                    ringTrack = withAlpha(onPrimary, 0.24f),
                    ringAccent = withAlpha(onPrimary, 0.92f),
                    icon = onPrimary,
                    label = onPrimary,
                    duration = withAlpha(onPrimary, 0.88f),
                    strokeWidthDp = 2.6f,
                )
            }
            KeepAliveWorkKind.WAITING_ANSWER,
            KeepAliveWorkKind.WAITING_APPROVAL -> {
                val content = agentContainerContentColor(c.warnContainer).toArgb()
                val warn = c.warn.toArgb()
                BallPalette(
                    fill = c.warnContainer.toArgb(),
                    border = warn,
                    ringTrack = withAlpha(warn, 0.24f),
                    ringAccent = warn,
                    icon = warn,
                    label = content,
                    duration = withAlpha(content, 0.84f),
                    strokeWidthDp = 2.6f,
                )
            }
            KeepAliveWorkKind.DEPLOYING,
            KeepAliveWorkKind.BUSY -> {
                val primary = c.primary.toArgb()
                val content = c.onPrimaryContainer.toArgb()
                BallPalette(
                    fill = c.primaryContainer.toArgb(),
                    border = withAlpha(primary, 0.35f),
                    ringTrack = withAlpha(primary, 0.22f),
                    ringAccent = primary,
                    icon = primary,
                    label = content,
                    duration = withAlpha(content, 0.82f),
                    strokeWidthDp = 2.5f,
                )
            }
            KeepAliveWorkKind.CONTAINER_RUNNING -> {
                val fill = (if (darkTheme) c.surfaceContainerHigh else c.surface).toArgb()
                val tertiary = c.tertiary.toArgb()
                BallPalette(
                    fill = fill,
                    border = tertiary,
                    ringTrack = withAlpha(tertiary, 0.22f),
                    ringAccent = tertiary,
                    icon = tertiary,
                    label = c.onSurface.toArgb(),
                    duration = c.onSurfaceVariant.toArgb(),
                    strokeWidthDp = 2.0f,
                )
            }
            KeepAliveWorkKind.COMPLETED -> {
                val content = agentContainerContentColor(c.tertiaryContainer).toArgb()
                val tertiary = c.tertiary.toArgb()
                BallPalette(
                    fill = c.tertiaryContainer.toArgb(),
                    border = tertiary,
                    ringTrack = withAlpha(tertiary, 0.22f),
                    ringAccent = tertiary,
                    icon = tertiary,
                    label = content,
                    duration = withAlpha(content, 0.84f),
                    strokeWidthDp = 2.0f,
                )
            }
            KeepAliveWorkKind.FAILED -> {
                val content = c.material.onErrorContainer.toArgb()
                val error = c.error.toArgb()
                BallPalette(
                    fill = c.errorContainer.toArgb(),
                    border = error,
                    ringTrack = withAlpha(error, 0.22f),
                    ringAccent = error,
                    icon = error,
                    label = content,
                    duration = withAlpha(content, 0.84f),
                    strokeWidthDp = 2.2f,
                )
            }
            KeepAliveWorkKind.STANDBY -> {
                val fill = (if (darkTheme) c.surfaceContainerHigh else c.surface).toArgb()
                BallPalette(
                    fill = fill,
                    border = c.outlineVariant.toArgb(),
                    ringTrack = c.outlineVariant.toArgb(),
                    ringAccent = c.primary.toArgb(),
                    icon = c.primary.toArgb(),
                    label = c.onSurface.toArgb(),
                    duration = c.onSurfaceVariant.toArgb(),
                    strokeWidthDp = 1.6f,
                )
            }
        }
    }

    private fun withAlpha(color: Int, factor: Float): Int {
        val baseAlpha = Color.alpha(color)
        val alpha = (baseAlpha * factor.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (alpha shl 24)
    }

    companion object {
        private const val ANIM_NONE = 0
        private const val ANIM_SPIN = 1
        private const val ANIM_PULSE = 2

        private val SYMBOL_GLYPHS = mapOf(
            "smart_toy" to "\uF06C",
            "help" to "\uE8FD",
            "gpp_maybe" to "\uF014",
            "downloading" to "\uF001",
            "sync" to "\uE627",
            "terminal" to "\uEB8E",
            "check_circle" to "\uF0BE",
            "error" to "\uF8B6",
            "shield" to "\uE9E0",
        )
    }
}
