package com.tapagent.app.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.tapagent.app.R
import com.tapagent.app.agent.AgentController
import com.tapagent.app.data.AgentLogEntry
import com.tapagent.app.data.AgentRunState
import com.tapagent.app.data.CoordinateMapper
import com.tapagent.app.data.KnowledgeStore
import com.tapagent.app.data.TaughtTarget
import com.tapagent.app.data.TaughtWorkflow
import com.tapagent.app.data.WorkflowStep
import com.tapagent.app.data.WorkflowStepType
import com.tapagent.app.ui.MainActivity
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Foreground service rendering the always-on-top floating AI auto-clicker overlay:
 * - Draggable collapsed pill with quick STOP button
 * - Expandable panel for AI Goal execution, Teach Target, Record Workflow, and Library
 * - Full-screen interactive target picker and workflow recorder overlays
 * - Non-touchable visual tap/swipe feedback layer
 */
class OverlayService : Service(), AgentController.Listener {

    companion object {
        const val ACTION_START = "com.tapagent.app.action.START_OVERLAY"
        const val ACTION_STOP = "com.tapagent.app.action.STOP_OVERLAY"
        private const val CHANNEL_ID = "tapagent_overlay_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, OverlayService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, OverlayService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var store: KnowledgeStore
    private lateinit var agent: AgentController
    private val mainHandler = Handler(Looper.getMainLooper())

    private var feedbackView: OverlayFeedbackView? = null
    private var pillView: View? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var captureOverlayView: View? = null

    private var pillStatusDot: View? = null
    private var pillStatusText: TextView? = null
    private var pillStopBtn: TextView? = null

    private var panelStatusText: TextView? = null
    private var goalInput: EditText? = null
    private var runGoalBtn: Button? = null
    private var stopGoalBtn: Button? = null
    private var logContainer: LinearLayout? = null
    private var libraryContainer: LinearLayout? = null
    private var showPinsBtn: Button? = null

    private var isPanelExpanded = false
    private var showingPins = false
    private var currentState = AgentRunState.IDLE
    private val logs = mutableListOf<AgentLogEntry>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        store = KnowledgeStore(this)
        agent = AgentController(this, store, this)
        startForegroundNotification()
        attachFeedbackOverlay()
        attachFloatingPill()
        attachExpandedPanel()
        setPanelExpanded(false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        agent.stop("Overlay closed")
        removeViewSafe(captureOverlayView)
        removeViewSafe(panelView)
        removeViewSafe(pillView)
        removeViewSafe(feedbackView)
        captureOverlayView = null
        panelView = null
        pillView = null
        feedbackView = null
        super.onDestroy()
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "TapAgent Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tapagent_launcher)
            .setContentTitle("TapAgent Overlay Active")
            .setContentText("Floating AI auto-clicker ready over your apps")
            .setContentIntent(openIntent)
            .addAction(0, "Stop Overlay", stopIntent)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun attachFeedbackOverlay() {
        val view = OverlayFeedbackView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        feedbackView = view
        windowManager.addView(view, params)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachFloatingPill() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedBg(Color.parseColor("#E6181C25"), dp(24), Color.parseColor("#6366F1"), dp(1))
            elevation = dp(8).toFloat()
        }

        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(8) }
            background = roundedBg(Color.parseColor("#10B981"), dp(5))
        }
        val label = TextView(this).apply {
            text = "TapAgent"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(0, 0, dp(6), 0)
        }
        val stopBtn = TextView(this).apply {
            text = "STOP"
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = roundedBg(Color.parseColor("#EF4444"), dp(12))
            visibility = View.GONE
            setOnClickListener { agent.stop("Stopped from floating pill") }
        }

        root.addView(dot)
        root.addView(label)
        root.addView(stopBtn)

        pillStatusDot = dot
        pillStatusText = label
        pillStopBtn = stopBtn

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(110)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        var initialX = 0
        var initialY = 0
        var downX = 0f
        var downY = 0f
        var dragging = false

        root.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downX = event.rawX
                    downY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) dragging = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager.updateViewLayout(root, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        setPanelExpanded(true)
                    }
                    true
                }
                else -> false
            }
        }

        pillView = root
        pillParams = params
        windowManager.addView(root, params)
    }

    private fun attachExpandedPanel() {
        val dm = resources.displayMetrics
        val panelWidth = (dm.widthPixels * 0.90f).toInt().coerceAtMost(dp(380))

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(14))
            background = roundedBg(Color.parseColor("#F5141821"), dp(18), Color.parseColor("#334155"), dp(1))
            elevation = dp(12).toFloat()
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val title = TextView(this).apply {
            text = "TapAgent AI Overlay"
            setTextColor(Color.WHITE)
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val minBtn = smallChipButton("Minimize", Color.parseColor("#334155")) { setPanelExpanded(false) }
        val closeBtn = smallChipButton("✕", Color.parseColor("#7F1D1D")) { stopSelf() }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(6)
        }
        header.addView(title)
        header.addView(minBtn)
        header.addView(closeBtn)
        outer.addView(header)

        // Status line
        val statusTv = TextView(this).apply {
            text = "Ready — teach targets or enter a goal"
            setTextColor(Color.parseColor("#22D3EE"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(8))
        }
        panelStatusText = statusTv
        outer.addView(statusTv)

        // Scrollable content area
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (dm.heightPixels * 0.62f).toInt()
            )
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(content)
        outer.addView(scroll)

        // --- AI Goal Section ---
        content.addView(sectionHeader("AI AGENT TASK"))
        val goalEt = EditText(this).apply {
            hint = "e.g. Collect all daily rewards and claim bonuses until done"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 13f
            minLines = 2
            maxLines = 4
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(Color.parseColor("#1E2433"), dp(10), Color.parseColor("#334155"), dp(1))
        }
        goalInput = goalEt
        content.addView(goalEt)

        val goalBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(10))
        }
        val runBtn = actionButton("▶ Run AI Agent", Color.parseColor("#6366F1")) {
            val goal = goalEt.text?.toString().orEmpty()
            if (goal.isBlank()) {
                Toast.makeText(this, "Enter a task for the AI agent", Toast.LENGTH_SHORT).show()
            } else {
                setPanelExpanded(false)
                agent.startGoal(goal)
            }
        }
        val stopBtn = actionButton("■ Stop", Color.parseColor("#EF4444")) {
            agent.stop("Stopped by user")
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
        }
        runGoalBtn = runBtn
        stopGoalBtn = stopBtn
        goalBtns.addView(runBtn)
        goalBtns.addView(stopBtn)
        content.addView(goalBtns)

        // --- Teach Section ---
        content.addView(sectionHeader("TEACH THE AGENT"))
        val teachRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(8))
        }
        val teachTargetBtn = actionButton("+ Teach Target", Color.parseColor("#0891B2")) {
            startTeachTargetMode()
        }
        val recordWfBtn = actionButton("+ Record Flow", Color.parseColor("#7C3AED")) {
            startRecordWorkflowMode()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
        }
        teachRow.addView(teachTargetBtn)
        teachRow.addView(recordWfBtn)
        content.addView(teachRow)

        val pinsBtn = actionButton("Show Taught Pins: OFF", Color.parseColor("#334155")) {
            showingPins = !showingPins
            refreshPins()
            showPinsBtn?.text = if (showingPins) "Show Taught Pins: ON" else "Show Taught Pins: OFF"
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(38)
            )
        }
        showPinsBtn = pinsBtn
        content.addView(pinsBtn)

        // --- Taught Library ---
        content.addView(sectionHeader("TAUGHT TARGETS & WORKFLOWS"))
        val libBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        libraryContainer = libBox
        content.addView(libBox)

        // --- Activity Log ---
        content.addView(sectionHeader("LIVE AGENT LOG"))
        val logBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        logContainer = logBox
        content.addView(logBox)

        val params = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        panelView = outer
        panelParams = params
        windowManager.addView(outer, params)
        refreshLibraryUi()
    }

    private fun setPanelExpanded(expanded: Boolean) {
        isPanelExpanded = expanded
        panelView?.visibility = if (expanded) View.VISIBLE else View.GONE
        pillView?.visibility = if (expanded) View.GONE else View.VISIBLE
        if (expanded) {
            refreshLibraryUi()
            refreshLogsUi()
        }
    }

    // =========================================================================
    // Teach Single Target Mode
    // =========================================================================
    @SuppressLint("ClickableViewAccessibility")
    private fun startTeachTargetMode() {
        setPanelExpanded(false)
        onStateChanged(AgentRunState.TEACHING_TARGET, "Tap anywhere to teach target")
        removeViewSafe(captureOverlayView)

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(75, 15, 23, 42))
        }

        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBg(Color.parseColor("#F0181C25"), dp(14), Color.parseColor("#22D3EE"), dp(1))
        }
        val msg = TextView(this).apply {
            text = "Tap the exact button/spot to teach"
            setTextColor(Color.WHITE)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val cancelBtn = smallChipButton("Cancel", Color.parseColor("#7F1D1D")) {
            closeCaptureOverlay()
            onStateChanged(AgentRunState.IDLE, "Cancelled")
            setPanelExpanded(true)
        }
        banner.addView(msg)
        banner.addView(cancelBtn)
        container.addView(
            banner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                setMargins(dp(16), dp(48), dp(16), 0)
            }
        )

        container.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                val (sw, sh) = realScreenSize()
                val nx = CoordinateMapper.toNormalized(event.rawX, sw)
                val ny = CoordinateMapper.toNormalized(event.rawY, sh)
                feedbackView?.showTap(nx, ny, "New Target", 1400L)
                showSaveTargetForm(container, nx, ny)
                true
            } else {
                true
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        captureOverlayView = container
        windowManager.addView(container, params)
    }

    private fun showSaveTargetForm(container: FrameLayout, normX: Int, normY: Int) {
        container.removeAllViews()
        container.setOnTouchListener(null)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedBg(Color.parseColor("#FA181C25"), dp(16), Color.parseColor("#22D3EE"), dp(1))
        }

        card.addView(TextView(this).apply {
            text = "Name This Target ($normX, $normY)"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(0, 0, 0, dp(10))
        })

        val nameInput = EditText(this).apply {
            hint = "Target name (e.g. Claim Button, Attack, Next)"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(Color.parseColor("#222836"), dp(10))
        }
        val descInput = EditText(this).apply {
            hint = "What does it do? (helps the AI decide when to click it)"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(Color.parseColor("#222836"), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        card.addView(nameInput)
        card.addView(descInput)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val saveBtn = actionButton("Save Target", Color.parseColor("#10B981")) {
            val name = nameInput.text?.toString()?.trim().orEmpty()
            if (name.isBlank()) {
                Toast.makeText(this, "Enter a name for this target", Toast.LENGTH_SHORT).show()
                return@actionButton
            }
            val target = TaughtTarget(
                name = name,
                description = descInput.text?.toString()?.trim().orEmpty(),
                normX = normX,
                normY = normY,
                packageName = TapAgentAccessibilityService.currentForegroundPackage
            )
            store.saveTarget(target)
            refreshPins()
            closeCaptureOverlay()
            onStateChanged(AgentRunState.IDLE, "Saved target '$name'")
            setPanelExpanded(true)
        }
        val cancelBtn = actionButton("Cancel", Color.parseColor("#475569")) {
            closeCaptureOverlay()
            onStateChanged(AgentRunState.IDLE, "Cancelled")
            setPanelExpanded(true)
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
        }
        btnRow.addView(saveBtn)
        btnRow.addView(cancelBtn)
        card.addView(btnRow)

        container.addView(
            card,
            FrameLayout.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.88f).toInt(),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
    }

    // =========================================================================
    // Record Multi-Step Workflow Mode
    // =========================================================================
    @SuppressLint("ClickableViewAccessibility")
    private fun startRecordWorkflowMode() {
        setPanelExpanded(false)
        onStateChanged(AgentRunState.RECORDING_WORKFLOW, "Recording workflow...")
        removeViewSafe(captureOverlayView)

        val recordedSteps = mutableListOf<WorkflowStep>()

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(65, 15, 23, 42))
        }

        val markersView = object : View(this) {
            val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#A855F7")
                style = Paint.Style.FILL
            }
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#22D3EE")
                strokeWidth = 6f
            }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 34f
                textAlign = Paint.Align.CENTER
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                for ((idx, step) in recordedSteps.withIndex()) {
                    val x = CoordinateMapper.toPixel(step.normX, width)
                    val y = CoordinateMapper.toPixel(step.normY, height)
                    if (step.type == WorkflowStepType.SWIPE) {
                        val ex = CoordinateMapper.toPixel(step.endNormX, width)
                        val ey = CoordinateMapper.toPixel(step.endNormY, height)
                        canvas.drawLine(x, y, ex, ey, linePaint)
                    }
                    if (step.type != WorkflowStepType.WAIT) {
                        canvas.drawCircle(x, y, 26f, circlePaint)
                        canvas.drawText("${idx + 1}", x, y + 12f, textPaint)
                    }
                }
            }
        }
        container.addView(
            markersView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val countLabel = TextView(this).apply {
            text = "Tap or drag to record steps (0)"
            setTextColor(Color.WHITE)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBg(Color.parseColor("#F2181C25"), dp(14), Color.parseColor("#A855F7"), dp(1))
        }
        toolbar.addView(countLabel)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        controls.addView(smallChipButton("+Wait 1s", Color.parseColor("#334155")) {
            recordedSteps.add(WorkflowStep(type = WorkflowStepType.WAIT, durationMs = 1000L, label = "Wait 1s"))
            countLabel.text = "Recorded ${recordedSteps.size} steps (added Wait 1s)"
        })
        controls.addView(smallChipButton("Undo", Color.parseColor("#475569")) {
            if (recordedSteps.isNotEmpty()) {
                recordedSteps.removeAt(recordedSteps.lastIndex)
                markersView.invalidate()
                countLabel.text = "Recorded ${recordedSteps.size} steps"
            }
        }.apply { (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(6) })
        controls.addView(smallChipButton("Save", Color.parseColor("#10B981")) {
            if (recordedSteps.isEmpty()) {
                Toast.makeText(this, "Record at least 1 step first", Toast.LENGTH_SHORT).show()
            } else {
                showSaveWorkflowForm(container, recordedSteps.toList())
            }
        }.apply { (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(6) })
        controls.addView(smallChipButton("Cancel", Color.parseColor("#7F1D1D")) {
            closeCaptureOverlay()
            onStateChanged(AgentRunState.IDLE, "Cancelled")
            setPanelExpanded(true)
        }.apply { (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(6) })
        toolbar.addView(controls)

        container.addView(
            toolbar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                setMargins(dp(14), dp(42), dp(14), 0)
            }
        )

        var downX = 0f
        var downY = 0f
        markersView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val (sw, sh) = realScreenSize()
                    val dist = hypot((event.rawX - downX).toDouble(), (event.rawY - downY).toDouble())
                    val sx = CoordinateMapper.toNormalized(downX, sw)
                    val sy = CoordinateMapper.toNormalized(downY, sh)
                    if (dist > 60.0) {
                        val ex = CoordinateMapper.toNormalized(event.rawX, sw)
                        val ey = CoordinateMapper.toNormalized(event.rawY, sh)
                        recordedSteps.add(
                            WorkflowStep(
                                type = WorkflowStepType.SWIPE,
                                normX = sx,
                                normY = sy,
                                endNormX = ex,
                                endNormY = ey,
                                durationMs = 350L,
                                delayAfterMs = 500L,
                                label = "Swipe #${recordedSteps.size + 1}"
                            )
                        )
                    } else {
                        recordedSteps.add(
                            WorkflowStep(
                                type = WorkflowStepType.TAP,
                                normX = sx,
                                normY = sy,
                                delayAfterMs = 500L,
                                label = "Tap #${recordedSteps.size + 1}"
                            )
                        )
                    }
                    markersView.invalidate()
                    countLabel.text = "Recorded ${recordedSteps.size} steps — tap/drag more or Save"
                    true
                }
                else -> true
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        captureOverlayView = container
        windowManager.addView(container, params)
    }

    private fun showSaveWorkflowForm(container: FrameLayout, steps: List<WorkflowStep>) {
        container.removeAllViews()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedBg(Color.parseColor("#FA181C25"), dp(16), Color.parseColor("#A855F7"), dp(1))
        }
        card.addView(TextView(this).apply {
            text = "Save Workflow (${steps.size} steps)"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(0, 0, 0, dp(10))
        })
        val nameInput = EditText(this).apply {
            hint = "Workflow name (e.g. Collect Daily Rewards)"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(Color.parseColor("#222836"), dp(10))
        }
        val descInput = EditText(this).apply {
            hint = "When should the AI agent use this workflow?"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(Color.parseColor("#222836"), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        card.addView(nameInput)
        card.addView(descInput)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        btnRow.addView(actionButton("Save Workflow", Color.parseColor("#10B981")) {
            val name = nameInput.text?.toString()?.trim().orEmpty()
            if (name.isBlank()) {
                Toast.makeText(this, "Enter a workflow name", Toast.LENGTH_SHORT).show()
                return@actionButton
            }
            store.saveWorkflow(
                TaughtWorkflow(
                    name = name,
                    description = descInput.text?.toString()?.trim().orEmpty(),
                    steps = steps,
                    packageName = TapAgentAccessibilityService.currentForegroundPackage
                )
            )
            closeCaptureOverlay()
            onStateChanged(AgentRunState.IDLE, "Saved workflow '$name'")
            setPanelExpanded(true)
        })
        btnRow.addView(actionButton("Cancel", Color.parseColor("#475569")) {
            closeCaptureOverlay()
            onStateChanged(AgentRunState.IDLE, "Cancelled")
            setPanelExpanded(true)
        }.apply { (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8) })
        card.addView(btnRow)

        container.addView(
            card,
            FrameLayout.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.88f).toInt(),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
    }

    private fun closeCaptureOverlay() {
        removeViewSafe(captureOverlayView)
        captureOverlayView = null
    }

    // =========================================================================
    // Library & Log UI Refresh
    // =========================================================================
    private fun refreshLibraryUi() {
        val box = libraryContainer ?: return
        box.removeAllViews()
        val targets = store.getTargets()
        val workflows = store.getWorkflows()

        if (targets.isEmpty() && workflows.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "Nothing taught yet. Use '+ Teach Target' or '+ Record Flow' over any app."
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
                setPadding(0, dp(4), 0, dp(8))
            })
            return
        }

        for (t in targets) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = roundedBg(Color.parseColor("#1E2433"), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val info = TextView(this).apply {
                text = "🎯 ${t.name} (${t.normX}, ${t.normY})"
                setTextColor(Color.WHITE)
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tapBtn = smallChipButton("Tap", Color.parseColor("#0891B2")) {
                setPanelExpanded(false)
                agent.testTarget(t)
            }
            val delBtn = smallChipButton("✕", Color.parseColor("#7F1D1D")) {
                store.deleteTarget(t.id)
                refreshPins()
                refreshLibraryUi()
            }.apply { (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(4) }
            row.addView(info)
            row.addView(tapBtn)
            row.addView(delBtn)
            box.addView(row)
        }

        for (w in workflows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = roundedBg(Color.parseColor("#241B35"), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val info = TextView(this).apply {
                text = "⚡ ${w.name} (${w.steps.size} steps)"
                setTextColor(Color.WHITE)
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val runBtn = smallChipButton("Run", Color.parseColor("#7C3AED")) {
                setPanelExpanded(false)
                agent.runWorkflowDirectly(w)
            }
            val delBtn = smallChipButton("✕", Color.parseColor("#7F1D1D")) {
                store.deleteWorkflow(w.id)
                refreshLibraryUi()
            }.apply { (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(4) }
            row.addView(info)
            row.addView(runBtn)
            row.addView(delBtn)
            box.addView(row)
        }
    }

    private fun refreshLogsUi() {
        val box = logContainer ?: return
        box.removeAllViews()
        if (logs.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "No agent activity yet."
                setTextColor(Color.parseColor("#64748B"))
                textSize = 11f
            })
            return
        }
        for (entry in logs.takeLast(12).reversed()) {
            box.addView(TextView(this).apply {
                text = "#${entry.stepNumber} ${entry.actionSummary}\n${entry.reasoning}"
                setTextColor(if (entry.isError) Color.parseColor("#FCA5A5") else Color.parseColor("#CBD5E1"))
                textSize = 11f
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = roundedBg(Color.parseColor("#181C25"), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
            })
        }
    }

    private fun refreshPins() {
        feedbackView?.setPins(showingPins, store.getTargets())
    }

    // =========================================================================
    // AgentController.Listener Callbacks
    // =========================================================================
    override fun onSetOverlayHiddenForCapture(hidden: Boolean) {
        mainHandler.post {
            val vis = if (hidden) View.INVISIBLE else View.VISIBLE
            feedbackView?.visibility = vis
            if (!isPanelExpanded) {
                pillView?.visibility = vis
            } else {
                panelView?.visibility = vis
            }
        }
    }

    override fun onShowTapIndicator(normX: Int, normY: Int, label: String) {
        mainHandler.post {
            feedbackView?.showTap(normX, normY, label)
        }
    }

    override fun onShowSwipeIndicator(startX: Int, startY: Int, endX: Int, endY: Int) {
        mainHandler.post {
            feedbackView?.showSwipe(startX, startY, endX, endY)
        }
    }

    override fun onStateChanged(state: AgentRunState, statusText: String) {
        mainHandler.post {
            currentState = state
            panelStatusText?.text = statusText
            pillStatusText?.text = when (state) {
                AgentRunState.RUNNING -> statusText.take(24)
                AgentRunState.TEACHING_TARGET -> "Teaching..."
                AgentRunState.RECORDING_WORKFLOW -> "Recording..."
                AgentRunState.PAUSED_FOR_USER -> "Needs input"
                AgentRunState.IDLE -> "TapAgent"
            }
            val dotColor = when (state) {
                AgentRunState.RUNNING -> Color.parseColor("#22D3EE")
                AgentRunState.TEACHING_TARGET, AgentRunState.RECORDING_WORKFLOW -> Color.parseColor("#F59E0B")
                AgentRunState.PAUSED_FOR_USER -> Color.parseColor("#F97316")
                AgentRunState.IDLE -> Color.parseColor("#10B981")
            }
            pillStatusDot?.background = roundedBg(dotColor, dp(5))
            pillStopBtn?.visibility = if (state == AgentRunState.RUNNING) View.VISIBLE else View.GONE
        }
    }

    override fun onLog(entry: AgentLogEntry) {
        mainHandler.post {
            logs.add(entry)
            if (logs.size > 50) logs.removeAt(0)
            if (isPanelExpanded) refreshLogsUi()
        }
    }

    override fun onAskUser(question: String) {
        mainHandler.post {
            setPanelExpanded(true)
            Toast.makeText(this, "Agent asks: $question", Toast.LENGTH_LONG).show()
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================
    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun removeViewSafe(view: View?) {
        if (view != null) {
            runCatching { windowManager.removeView(view) }
        }
    }

    private fun sectionHeader(title: String): TextView {
        return TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            setPadding(0, dp(10), 0, dp(4))
        }
    }

    private fun actionButton(label: String, bgColor: Int, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 12f
            background = roundedBg(bgColor, dp(10))
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
            setOnClickListener { onClick() }
        }
    }

    private fun smallChipButton(label: String, bgColor: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedBg(bgColor, dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }
    }

    private fun roundedBg(
        fillColor: Int,
        radiusPx: Int,
        strokeColor: Int? = null,
        strokeWidthPx: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fillColor)
            if (strokeColor != null && strokeWidthPx > 0) {
                setStroke(strokeWidthPx, strokeColor)
            }
        }
    }

    private fun realScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
