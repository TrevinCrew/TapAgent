package com.tapagent.app.data

import java.util.UUID

/**
 * A named UI target taught by the user on top of any app or game.
 * Coordinates are normalized to 0..1000 so they adapt cleanly across scaling.
 */
data class TaughtTarget(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val description: String = "",
    val normX: Int,
    val normY: Int,
    val packageName: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

enum class WorkflowStepType {
    TAP,
    TAP_TARGET,
    LONG_PRESS,
    SWIPE,
    WAIT,
    BACK,
    HOME
}

data class WorkflowStep(
    val type: WorkflowStepType,
    val normX: Int = 500,
    val normY: Int = 500,
    val endNormX: Int = 500,
    val endNormY: Int = 500,
    val targetName: String = "",
    val durationMs: Long = 100L,
    val delayAfterMs: Long = 400L,
    val label: String = ""
)

/**
 * A reusable multi-step macro/workflow taught by the user.
 * Can be played directly from the overlay OR invoked by the AI agent as a tool.
 */
data class TaughtWorkflow(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val description: String = "",
    val steps: List<WorkflowStep>,
    val packageName: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

enum class AiProvider {
    GEMINI,
    OPENAI_COMPATIBLE,
    ON_DEVICE
}

data class AgentSettings(
    val provider: AiProvider = AiProvider.GEMINI,
    val apiKey: String = "",
    val model: String = "gemini-3.5-flash-lite",
    val baseUrl: String = "https://generativelanguage.googleapis.com",
    val stepDelayMs: Long = 1400L,
    val maxSteps: Int = 35,
    val drawGridForAi: Boolean = true,
    val showTapIndicators: Boolean = true,
    val localModelPath: String = "",
    val localUseGpu: Boolean = true
)

/**
 * A live clickable or labeled UI element detected on screen via AccessibilityService.
 */
data class UiElement(
    val id: Int,
    val label: String,
    val normX: Int,
    val normY: Int,
    val clickable: Boolean = true
)

sealed class AgentAction(val reason: String) {
    class Tap(val normX: Int, val normY: Int, reason: String) : AgentAction(reason)
    class TapElement(val elementId: Int, reason: String) : AgentAction(reason)
    class TapTarget(val targetName: String, reason: String) : AgentAction(reason)
    class RunWorkflow(val workflowName: String, reason: String) : AgentAction(reason)
    class LongPress(val normX: Int, val normY: Int, val durationMs: Long, reason: String) : AgentAction(reason)
    class Swipe(
        val startX: Int,
        val startY: Int,
        val endX: Int,
        val endY: Int,
        val durationMs: Long,
        reason: String
    ) : AgentAction(reason)
    class Wait(val durationMs: Long, reason: String) : AgentAction(reason)
    class Back(reason: String) : AgentAction(reason)
    class Home(reason: String) : AgentAction(reason)
    class Done(val summary: String, reason: String) : AgentAction(reason)
    class AskUser(val question: String, reason: String) : AgentAction(reason)
}

enum class AgentRunState {
    IDLE,
    RUNNING,
    PAUSED_FOR_USER,
    TEACHING_TARGET,
    RECORDING_WORKFLOW
}

data class AgentLogEntry(
    val timestampMs: Long = System.currentTimeMillis(),
    val stepNumber: Int,
    val actionSummary: String,
    val reasoning: String,
    val isError: Boolean = false
)
