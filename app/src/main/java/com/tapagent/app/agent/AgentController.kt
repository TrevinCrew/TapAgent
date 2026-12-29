package com.tapagent.app.agent

import android.content.Context
import com.tapagent.app.data.AgentAction
import com.tapagent.app.data.AgentLogEntry
import com.tapagent.app.data.AgentRunState
import com.tapagent.app.data.AiProvider
import com.tapagent.app.data.CoordinateMapper
import com.tapagent.app.data.KnowledgeStore
import com.tapagent.app.data.TaughtTarget
import com.tapagent.app.data.TaughtWorkflow
import com.tapagent.app.data.WorkflowStepType
import com.tapagent.app.service.TapAgentAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Orchestrates the continuous observe -> think -> act loop for AI tasks
 * as well as direct execution of user-taught targets and workflows.
 */
class AgentController(
    private val context: Context,
    private val store: KnowledgeStore,
    private val listener: Listener
) {
    interface Listener {
        fun onSetOverlayHiddenForCapture(hidden: Boolean)
        fun onShowTapIndicator(normX: Int, normY: Int, label: String)
        fun onShowSwipeIndicator(startX: Int, startY: Int, endX: Int, endY: Int)
        fun onStateChanged(state: AgentRunState, statusText: String)
        fun onLog(entry: AgentLogEntry)
        fun onAskUser(question: String)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val visionClient = VisionClient()
    private var activeJob: Job? = null

    val isRunning: Boolean
        get() = activeJob?.isActive == true

    fun stop(reason: String = "Stopped by user") {
        activeJob?.cancel()
        activeJob = null
        listener.onSetOverlayHiddenForCapture(false)
        listener.onStateChanged(AgentRunState.IDLE, reason)
    }

    fun testTarget(target: TaughtTarget) {
        stop("Testing target")
        activeJob = scope.launch {
            val svc = TapAgentAccessibilityService.instance
            if (svc == null) {
                logError(0, "Accessibility Service is not enabled.")
                listener.onStateChanged(AgentRunState.IDLE, "Enable Accessibility Service")
                return@launch
            }
            listener.onStateChanged(AgentRunState.RUNNING, "Tapping '${target.name}'...")
            val (w, h) = screenSize()
            val px = CoordinateMapper.toPixel(target.normX, w)
            val py = CoordinateMapper.toPixel(target.normY, h)
            listener.onShowTapIndicator(target.normX, target.normY, target.name)
            delay(150L)
            svc.tap(px, py)
            listener.onLog(
                AgentLogEntry(
                    stepNumber = 1,
                    actionSummary = "Tap '${target.name}' (${target.normX}, ${target.normY})",
                    reasoning = "Direct target test"
                )
            )
            listener.onStateChanged(AgentRunState.IDLE, "Tapped '${target.name}'")
        }
    }

    fun runWorkflowDirectly(workflow: TaughtWorkflow, repeatCount: Int = 1) {
        stop("Starting workflow")
        activeJob = scope.launch {
            val svc = TapAgentAccessibilityService.instance
            if (svc == null) {
                logError(0, "Accessibility Service is not enabled.")
                listener.onStateChanged(AgentRunState.IDLE, "Enable Accessibility Service")
                return@launch
            }
            listener.onStateChanged(AgentRunState.RUNNING, "Running '${workflow.name}'...")
            try {
                for (loop in 1..repeatCount.coerceAtLeast(1)) {
                    if (!isActive) break
                    executeWorkflowSteps(svc, workflow, loop)
                }
                listener.onStateChanged(AgentRunState.IDLE, "Finished '${workflow.name}'")
            } catch (_: CancellationException) {
                listener.onStateChanged(AgentRunState.IDLE, "Workflow stopped")
            } catch (t: Throwable) {
                logError(0, "Workflow error: ${t.message}")
                listener.onStateChanged(AgentRunState.IDLE, "Error: ${t.message}")
            }
        }
    }

    fun startGoal(goal: String) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isBlank()) {
            listener.onStateChanged(AgentRunState.IDLE, "Enter a task first")
            return
        }
        stop("Starting AI goal")

        activeJob = scope.launch {
            val svc = TapAgentAccessibilityService.instance
            if (svc == null) {
                logError(0, "Accessibility Service is not enabled.")
                listener.onStateChanged(AgentRunState.IDLE, "Enable Accessibility Service")
                return@launch
            }

            val settings = store.getSettings()
            if (settings.provider == AiProvider.GEMINI && settings.apiKey.isBlank()) {
                logError(0, "Missing Gemini API key. Set it in TapAgent Settings.")
                listener.onStateChanged(AgentRunState.IDLE, "Missing API key")
                return@launch
            }
            if (settings.provider == AiProvider.ON_DEVICE && settings.localModelPath.isBlank()) {
                logError(0, "No local .litertlm model selected. Download or pick one in TapAgent Settings.")
                listener.onStateChanged(AgentRunState.IDLE, "No local model")
                return@launch
            }

            listener.onStateChanged(AgentRunState.RUNNING, "Agent started...")
            val history = mutableListOf<String>()

            try {
                for (step in 1..settings.maxSteps) {
                    if (!isActive) break
                    listener.onStateChanged(AgentRunState.RUNNING, "Step $step/${settings.maxSteps}: Observing...")

                    // Hide overlay briefly so screenshot shows clean app/game content
                    listener.onSetOverlayHiddenForCapture(true)
                    delay(180L)
                    val bitmap = svc.captureScreen()
                    listener.onSetOverlayHiddenForCapture(false)

                    if (bitmap == null) {
                        logError(step, "Failed to capture screen. On Android 10, enable MediaProjection in TapAgent.")
                        listener.onStateChanged(AgentRunState.IDLE, "Screen capture failed")
                        return@launch
                    }

                    val targets = store.getTargets()
                    val workflows = store.getWorkflows()

                    val action = if (settings.provider == AiProvider.ON_DEVICE) {
                        val jpegBytes = ScreenAnnotator.encodeJpegBytes(
                            source = bitmap,
                            targets = targets,
                            drawGrid = settings.drawGridForAi,
                            maxDimension = 640
                        )
                        bitmap.recycle()
                        val frameFile = java.io.File(context.cacheDir, "tapagent_frame.jpg")
                        frameFile.writeBytes(jpegBytes)

                        val prompt = visionClient.buildPrompt(
                            goal = cleanGoal,
                            foregroundPackage = TapAgentAccessibilityService.currentForegroundPackage,
                            targets = targets,
                            workflows = workflows,
                            recentHistory = history,
                            stepNumber = step
                        )
                        LocalModelEngine.decideNextAction(
                            context = context,
                            modelPath = settings.localModelPath,
                            useGpu = settings.localUseGpu,
                            prompt = prompt,
                            imageFilePath = frameFile.absolutePath,
                            onStatus = { status ->
                                listener.onStateChanged(AgentRunState.RUNNING, status)
                            }
                        )
                    } else {
                        val encoded = ScreenAnnotator.encodeForVision(
                            source = bitmap,
                            targets = targets,
                            drawGrid = settings.drawGridForAi
                        )
                        bitmap.recycle()

                        listener.onStateChanged(AgentRunState.RUNNING, "Step $step/${settings.maxSteps}: Thinking...")
                        visionClient.decideNextAction(
                            settings = settings,
                            goal = cleanGoal,
                            foregroundPackage = TapAgentAccessibilityService.currentForegroundPackage,
                            screenshotBase64 = encoded,
                            targets = targets,
                            workflows = workflows,
                            recentHistory = history,
                            stepNumber = step,
                            onStatus = { status ->
                                listener.onStateChanged(AgentRunState.RUNNING, status)
                            }
                        )
                    }

                    if (!isActive) break

                    val summary = executeAgentAction(svc, action, step, settings.showTapIndicators)
                    history.add("Step $step: $summary")

                    when (action) {
                        is AgentAction.Done -> {
                            listener.onStateChanged(AgentRunState.IDLE, "Done: ${action.summary}")
                            return@launch
                        }
                        is AgentAction.AskUser -> {
                            listener.onStateChanged(AgentRunState.PAUSED_FOR_USER, "Paused: ${action.question}")
                            listener.onAskUser(action.question)
                            return@launch
                        }
                        else -> {
                            delay(settings.stepDelayMs)
                        }
                    }
                }
                listener.onStateChanged(AgentRunState.IDLE, "Reached max steps (${settings.maxSteps})")
            } catch (_: CancellationException) {
                listener.onSetOverlayHiddenForCapture(false)
                listener.onStateChanged(AgentRunState.IDLE, "Agent stopped")
            } catch (t: Throwable) {
                listener.onSetOverlayHiddenForCapture(false)
                logError(history.size + 1, "Agent error: ${t.message ?: t.javaClass.simpleName}")
                listener.onStateChanged(AgentRunState.IDLE, "Error: ${t.message?.take(48) ?: "Unknown"}")
            }
        }
    }

    private suspend fun executeAgentAction(
        svc: TapAgentAccessibilityService,
        action: AgentAction,
        step: Int,
        showIndicators: Boolean
    ): String {
        val (w, h) = screenSize()
        return when (action) {
            is AgentAction.Tap -> {
                if (showIndicators) listener.onShowTapIndicator(action.normX, action.normY, "Tap #$step")
                delay(120L)
                svc.tap(
                    CoordinateMapper.toPixel(action.normX, w),
                    CoordinateMapper.toPixel(action.normY, h)
                )
                val summary = "Tap (${action.normX}, ${action.normY})"
                listener.onLog(AgentLogEntry(stepNumber = step, actionSummary = summary, reasoning = action.reason))
                summary
            }
            is AgentAction.TapTarget -> {
                val target = store.findTargetByName(action.targetName)
                if (target == null) {
                    val summary = "Unknown target '${action.targetName}'"
                    logError(step, summary)
                    summary
                } else {
                    if (showIndicators) listener.onShowTapIndicator(target.normX, target.normY, target.name)
                    delay(120L)
                    svc.tap(
                        CoordinateMapper.toPixel(target.normX, w),
                        CoordinateMapper.toPixel(target.normY, h)
                    )
                    val summary = "Tap target '${target.name}' (${target.normX}, ${target.normY})"
                    listener.onLog(AgentLogEntry(stepNumber = step, actionSummary = summary, reasoning = action.reason))
                    summary
                }
            }
            is AgentAction.RunWorkflow -> {
                val wf = store.findWorkflowByName(action.workflowName)
                if (wf == null) {
                    val summary = "Unknown workflow '${action.workflowName}'"
                    logError(step, summary)
                    summary
                } else {
                    listener.onLog(
                        AgentLogEntry(
                            stepNumber = step,
                            actionSummary = "Run workflow '${wf.name}' (${wf.steps.size} steps)",
                            reasoning = action.reason
                        )
                    )
                    executeWorkflowSteps(svc, wf, step)
                    "Ran workflow '${wf.name}'"
                }
            }
            is AgentAction.LongPress -> {
                if (showIndicators) listener.onShowTapIndicator(action.normX, action.normY, "Hold")
                delay(120L)
                svc.longPress(
                    CoordinateMapper.toPixel(action.normX, w),
                    CoordinateMapper.toPixel(action.normY, h),
                    action.durationMs
                )
                val summary = "Long press (${action.normX}, ${action.normY}) ${action.durationMs}ms"
                listener.onLog(AgentLogEntry(stepNumber = step, actionSummary = summary, reasoning = action.reason))
                summary
            }
            is AgentAction.Swipe -> {
                if (showIndicators) {
                    listener.onShowSwipeIndicator(action.startX, action.startY, action.endX, action.endY)
                }
                delay(120L)
                svc.swipe(
                    CoordinateMapper.toPixel(action.startX, w),
                    CoordinateMapper.toPixel(action.startY, h),
                    CoordinateMapper.toPixel(action.endX, w),
                    CoordinateMapper.toPixel(action.endY, h),
                    action.durationMs
                )
                val summary = "Swipe (${action.startX},${action.startY}) -> (${action.endX},${action.endY})"
                listener.onLog(AgentLogEntry(stepNumber = step, actionSummary = summary, reasoning = action.reason))
                summary
            }
            is AgentAction.Wait -> {
                val summary = "Wait ${action.durationMs}ms"
                listener.onLog(AgentLogEntry(stepNumber = step, actionSummary = summary, reasoning = action.reason))
                delay(action.durationMs)
                summary
            }
            is AgentAction.Back -> {
                svc.pressBack()
                val summary = "Press Back"
                listener.onLog(AgentLogEntry(stepNumber = step, actionSummary = summary, reasoning = action.reason))
                summary
            }
            is AgentAction.Home -> {
                svc.pressHome()
                val summary = "Press Home"
                listener.onLog(AgentLogEntry(stepNumber = step, actionSummary = summary, reasoning = action.reason))
                summary
            }
            is AgentAction.Done -> {
                val summary = "DONE: ${action.summary}"
                listener.onLog(AgentLogEntry(stepNumber = step, actionSummary = summary, reasoning = action.reason))
                summary
            }
            is AgentAction.AskUser -> {
                val summary = "ASK USER: ${action.question}"
                listener.onLog(AgentLogEntry(stepNumber = step, actionSummary = summary, reasoning = action.reason))
                summary
            }
        }
    }

    private suspend fun executeWorkflowSteps(
        svc: TapAgentAccessibilityService,
        workflow: TaughtWorkflow,
        stepNum: Int
    ) {
        val (w, h) = screenSize()
        val showIndicators = store.getSettings().showTapIndicators
        for ((idx, wfStep) in workflow.steps.withIndex()) {
            when (wfStep.type) {
                WorkflowStepType.TAP -> {
                    if (showIndicators) {
                        listener.onShowTapIndicator(wfStep.normX, wfStep.normY, wfStep.label.ifBlank { "${workflow.name}#${idx + 1}" })
                    }
                    svc.tap(
                        CoordinateMapper.toPixel(wfStep.normX, w),
                        CoordinateMapper.toPixel(wfStep.normY, h)
                    )
                }
                WorkflowStepType.TAP_TARGET -> {
                    val target = store.findTargetByName(wfStep.targetName)
                    if (target != null) {
                        if (showIndicators) listener.onShowTapIndicator(target.normX, target.normY, target.name)
                        svc.tap(
                            CoordinateMapper.toPixel(target.normX, w),
                            CoordinateMapper.toPixel(target.normY, h)
                        )
                    }
                }
                WorkflowStepType.LONG_PRESS -> {
                    if (showIndicators) listener.onShowTapIndicator(wfStep.normX, wfStep.normY, "Hold")
                    svc.longPress(
                        CoordinateMapper.toPixel(wfStep.normX, w),
                        CoordinateMapper.toPixel(wfStep.normY, h),
                        wfStep.durationMs
                    )
                }
                WorkflowStepType.SWIPE -> {
                    if (showIndicators) {
                        listener.onShowSwipeIndicator(wfStep.normX, wfStep.normY, wfStep.endNormX, wfStep.endNormY)
                    }
                    svc.swipe(
                        CoordinateMapper.toPixel(wfStep.normX, w),
                        CoordinateMapper.toPixel(wfStep.normY, h),
                        CoordinateMapper.toPixel(wfStep.endNormX, w),
                        CoordinateMapper.toPixel(wfStep.endNormY, h),
                        wfStep.durationMs
                    )
                }
                WorkflowStepType.WAIT -> {
                    delay(wfStep.durationMs.coerceAtLeast(100L))
                }
                WorkflowStepType.BACK -> svc.pressBack()
                WorkflowStepType.HOME -> svc.pressHome()
            }
            if (wfStep.delayAfterMs > 0L && wfStep.type != WorkflowStepType.WAIT) {
                delay(wfStep.delayAfterMs)
            }
        }
        listener.onLog(
            AgentLogEntry(
                stepNumber = stepNum,
                actionSummary = "Completed workflow '${workflow.name}'",
                reasoning = "${workflow.steps.size} steps executed"
            )
        )
    }

    private fun logError(step: Int, msg: String) {
        listener.onLog(
            AgentLogEntry(
                stepNumber = step,
                actionSummary = "Error",
                reasoning = msg,
                isError = true
            )
        )
    }

    private fun screenSize(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = context.resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }
}
