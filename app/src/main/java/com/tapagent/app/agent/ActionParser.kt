package com.tapagent.app.agent

import com.tapagent.app.data.AgentAction
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Parses structured JSON responses from Gemini, LocalAI (Gemma 4 E4B/E2B), or
 * OpenAI-compatible vision models into strongly-typed AgentAction instances.
 *
 * Robustly handles:
 * - <thought>...</thought> reasoning blocks
 * - tap_element (Set-of-Mark numbered UI badges)
 * - integer 0..1000 coordinates, float 0.0..1.0 coordinates, and [x, y] arrays
 * - Never silently falls back to (500, 500) when coordinates are missing
 */
object ActionParser {

    fun parse(rawText: String): AgentAction {
        val cleaned = extractJsonObject(rawText)
        val json = JSONObject(cleaned)
        val action = json.optString("action", "").trim().lowercase()
        val reason = json.optString("reason", json.optString("thought", "")).trim()

        return when (action) {
            "tap_element", "click_element", "element" -> {
                val id = parseOptionalInt(json, "id")
                    ?: parseOptionalInt(json, "element_id")
                    ?: parseOptionalInt(json, "index")
                if (id == null || id <= 0) {
                    AgentAction.Wait(800L, "Model returned tap_element without valid id; retrying.")
                } else {
                    AgentAction.TapElement(id, reason)
                }
            }
            "tap", "click" -> {
                val coords = extractPoint(json)
                if (coords == null) {
                    AgentAction.Wait(800L, "Model returned tap without valid coordinates; retrying.")
                } else {
                    AgentAction.Tap(coords.first, coords.second, reason)
                }
            }
            "tap_target", "click_target" -> {
                val name = json.optString("target", json.optString("target_name", "")).trim()
                if (name.isBlank()) {
                    AgentAction.Wait(800L, "Model returned tap_target without target name; retrying.")
                } else {
                    AgentAction.TapTarget(name, reason)
                }
            }
            "run_workflow", "workflow" -> {
                val name = json.optString("workflow", json.optString("workflow_name", "")).trim()
                if (name.isBlank()) {
                    AgentAction.Wait(800L, "Model returned run_workflow without workflow name; retrying.")
                } else {
                    AgentAction.RunWorkflow(name, reason)
                }
            }
            "long_press", "hold" -> {
                val coords = extractPoint(json)
                if (coords == null) {
                    AgentAction.Wait(800L, "Model returned long_press without valid coordinates; retrying.")
                } else {
                    val duration = json.optLong("duration_ms", 650L).coerceIn(300L, 5000L)
                    AgentAction.LongPress(coords.first, coords.second, duration, reason)
                }
            }
            "swipe", "drag" -> {
                val sx = parseCoord(json, "start_x") ?: parseCoord(json, "x1") ?: 500
                val sy = parseCoord(json, "start_y") ?: parseCoord(json, "y1") ?: 750
                val ex = parseCoord(json, "end_x") ?: parseCoord(json, "x2") ?: 500
                val ey = parseCoord(json, "end_y") ?: parseCoord(json, "y2") ?: 250
                val duration = json.optLong("duration_ms", 350L).coerceIn(80L, 3000L)
                AgentAction.Swipe(sx, sy, ex, ey, duration, reason)
            }
            "wait", "sleep" -> {
                val duration = json.optLong("duration_ms", 1200L).coerceIn(200L, 15000L)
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
                AgentAction.Wait(1000L, "Unrecognized action '$action'. Retrying.")
            }
        }
    }

    private fun extractPoint(json: JSONObject): Pair<Int, Int>? {
        val x = parseCoord(json, "x")
        val y = parseCoord(json, "y")
        if (x != null && y != null) return x to y

        for (arrKey in listOf("point", "coordinates", "coords", "pos")) {
            val arr: JSONArray? = json.optJSONArray(arrKey)
            if (arr != null && arr.length() >= 2) {
                val ax = normalizeValue(arr.opt(0))
                val ay = normalizeValue(arr.opt(1))
                if (ax != null && ay != null) return ax to ay
            }
        }
        return null
    }

    private fun parseCoord(json: JSONObject, key: String): Int? {
        if (!json.has(key) || json.isNull(key)) return null
        return normalizeValue(json.opt(key))
    }

    private fun normalizeValue(raw: Any?): Int? {
        val d = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        if (d.isNaN() || d.isInfinite()) return null
        // Auto-convert 0.0..1.0 normalized floats (e.g. 0.25 -> 250)
        val scaled = if (d > 0.0 && d <= 1.0) (d * 1000.0).roundToInt() else d.roundToInt()
        return scaled.coerceIn(0, 1000)
    }

    private fun parseOptionalInt(json: JSONObject, key: String): Int? {
        if (!json.has(key) || json.isNull(key)) return null
        return when (val v = json.opt(key)) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    internal fun extractJsonObject(raw: String): String {
        val noThought = raw
            .replace(Regex("<thought>[\\s\\S]*?</thought>", RegexOption.IGNORE_CASE), "")
            .trim()
        val withoutFences = if (noThought.startsWith("```")) {
            noThought
                .removePrefix("```json")
                .removePrefix("```JSON")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
        } else {
            noThought
        }
        val firstBrace = withoutFences.indexOf('{')
        val lastBrace = withoutFences.lastIndexOf('}')
        if (firstBrace in 0 until lastBrace) {
            return withoutFences.substring(firstBrace, lastBrace + 1)
        }
        return withoutFences
    }
}
