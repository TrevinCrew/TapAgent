package com.tapagent.app.agent

import com.tapagent.app.data.AgentAction
import org.json.JSONObject

/**
 * Parses structured JSON responses from Gemini or OpenAI-compatible vision models
 * into strongly-typed AgentAction instances.
 */
object ActionParser {

    fun parse(rawText: String): AgentAction {
        val cleaned = extractJsonObject(rawText)
        val json = JSONObject(cleaned)
        val action = json.optString("action", "").trim().lowercase()
        val reason = json.optString("reason", json.optString("thought", "")).trim()

        return when (action) {
            "tap", "click" -> {
                val x = json.optInt("x", 500).coerceIn(0, 1000)
                val y = json.optInt("y", 500).coerceIn(0, 1000)
                AgentAction.Tap(x, y, reason)
            }
            "tap_target", "click_target" -> {
                val name = json.optString("target", json.optString("target_name", "")).trim()
                if (name.isBlank()) {
                    AgentAction.Wait(1000L, "Model returned tap_target without target name; waiting.")
                } else {
                    AgentAction.TapTarget(name, reason)
                }
            }
            "run_workflow", "workflow" -> {
                val name = json.optString("workflow", json.optString("workflow_name", "")).trim()
                if (name.isBlank()) {
                    AgentAction.Wait(1000L, "Model returned run_workflow without workflow name; waiting.")
                } else {
                    AgentAction.RunWorkflow(name, reason)
                }
            }
            "long_press", "hold" -> {
                val x = json.optInt("x", 500).coerceIn(0, 1000)
                val y = json.optInt("y", 500).coerceIn(0, 1000)
                val duration = json.optLong("duration_ms", 650L).coerceIn(300L, 5000L)
                AgentAction.LongPress(x, y, duration, reason)
            }
            "swipe", "drag" -> {
                val sx = json.optInt("start_x", json.optInt("x1", 500)).coerceIn(0, 1000)
                val sy = json.optInt("start_y", json.optInt("y1", 700)).coerceIn(0, 1000)
                val ex = json.optInt("end_x", json.optInt("x2", 500)).coerceIn(0, 1000)
                val ey = json.optInt("end_y", json.optInt("y2", 300)).coerceIn(0, 1000)
                val duration = json.optLong("duration_ms", 350L).coerceIn(80L, 3000L)
                AgentAction.Swipe(sx, sy, ex, ey, duration, reason)
            }
            "wait", "sleep" -> {
                val duration = json.optLong("duration_ms", 1500L).coerceIn(200L, 15000L)
                AgentAction.Wait(duration, reason)
            }
            "back" -> AgentAction.Back(reason)
            "home" -> AgentAction.Home(reason)
            "done", "finish", "complete" -> {
                val summary = json.optString("summary", reason.ifBlank { "Task completed." })
                AgentAction.Done(summary, reason)
            }
            "ask_user", "ask" -> {
                val question = json.optString("question", reason.ifBlank { "Need guidance to continue." })
                AgentAction.AskUser(question, reason)
            }
            else -> {
                AgentAction.Wait(1200L, "Unrecognized action '$action'. Waiting before retrying.")
            }
        }
    }

    internal fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        // Strip markdown code fences if present
        val withoutFences = if (trimmed.startsWith("```")) {
            trimmed
                .removePrefix("```json")
                .removePrefix("```JSON")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
        } else {
            trimmed
        }
        val firstBrace = withoutFences.indexOf('{')
        val lastBrace = withoutFences.lastIndexOf('}')
        if (firstBrace in 0 until lastBrace) {
            return withoutFences.substring(firstBrace, lastBrace + 1)
        }
        return withoutFences
    }
}
