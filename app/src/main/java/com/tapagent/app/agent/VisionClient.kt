package com.tapagent.app.agent

import com.tapagent.app.data.AgentAction
import com.tapagent.app.data.AgentSettings
import com.tapagent.app.data.AiProvider
import com.tapagent.app.data.TaughtTarget
import com.tapagent.app.data.TaughtWorkflow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Vision LLM client supporting Google Gemini API and any OpenAI-compatible
 * multimodal endpoint (OpenAI, Ollama, LM Studio, OpenRouter, etc.).
 */
class VisionClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun decideNextAction(
        settings: AgentSettings,
        goal: String,
        foregroundPackage: String,
        screenshotBase64: String,
        targets: List<TaughtTarget>,
        workflows: List<TaughtWorkflow>,
        recentHistory: List<String>,
        stepNumber: Int
    ): AgentAction {
        val prompt = buildPrompt(
            goal = goal,
            foregroundPackage = foregroundPackage,
            targets = targets,
            workflows = workflows,
            recentHistory = recentHistory,
            stepNumber = stepNumber
        )

        val rawResponse = when (settings.provider) {
            AiProvider.GEMINI -> callGemini(settings, prompt, screenshotBase64)
            AiProvider.OPENAI_COMPATIBLE -> callOpenAiCompatible(settings, prompt, screenshotBase64)
        }
        return ActionParser.parse(rawResponse)
    }

    /**
     * Lightweight live check to verify the API key, model, and endpoint work.
     */
    fun testConnection(settings: AgentSettings): Pair<Boolean, String> {
        return try {
            when (settings.provider) {
                AiProvider.GEMINI -> {
                    if (settings.apiKey.isBlank()) {
                        return false to "API key is empty."
                    }
                    val base = settings.baseUrl.trimEnd('/').ifBlank { "https://generativelanguage.googleapis.com" }
                    val model = settings.model.ifBlank { "gemini-2.5-flash" }
                    val url = "$base/v1beta/models/$model:generateContent"
                    val bodyJson = JSONObject().apply {
                        put(
                            "contents",
                            JSONArray().put(
                                JSONObject().apply {
                                    put("role", "user")
                                    put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK only.")))
                                }
                            )
                        )
                    }
                    val req = Request.Builder()
                        .url(url)
                        .header("x-goog-api-key", settings.apiKey.trim())
                        .post(bodyJson.toString().toRequestBody(jsonMediaType))
                        .build()
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            false to "HTTP ${resp.code}: ${body.take(180)}"
                        } else {
                            val reply = runCatching {
                                JSONObject(body)
                                    .getJSONArray("candidates")
                                    .getJSONObject(0)
                                    .getJSONObject("content")
                                    .getJSONArray("parts")
                                    .getJSONObject(0)
                                    .getString("text")
                                    .trim()
                            }.getOrDefault("OK")
                            true to "Connected to $model! Reply: ${reply.take(40)}"
                        }
                    }
                }
                AiProvider.OPENAI_COMPATIBLE -> {
                    val base = settings.baseUrl.trimEnd('/').ifBlank { "https://api.openai.com" }
                    val url = if (base.endsWith("/chat/completions")) {
                        base
                    } else if (base.endsWith("/v1")) {
                        "$base/chat/completions"
                    } else {
                        "$base/v1/chat/completions"
                    }
                    val model = settings.model.ifBlank { "gpt-4o-mini" }
                    val bodyJson = JSONObject().apply {
                        put("model", model)
                        put(
                            "messages",
                            JSONArray().put(
                                JSONObject().put("role", "user").put("content", "Reply with OK only.")
                            )
                        )
                    }
                    val builder = Request.Builder()
                        .url(url)
                        .post(bodyJson.toString().toRequestBody(jsonMediaType))
                    if (settings.apiKey.isNotBlank()) {
                        builder.header("Authorization", "Bearer ${settings.apiKey.trim()}")
                    }
                    client.newCall(builder.build()).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            false to "HTTP ${resp.code}: ${body.take(180)}"
                        } else {
                            true to "Connected to $model!"
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        }
    }

    private fun buildPrompt(
        goal: String,
        foregroundPackage: String,
        targets: List<TaughtTarget>,
        workflows: List<TaughtWorkflow>,
        recentHistory: List<String>,
        stepNumber: Int
    ): String {
        val sb = StringBuilder()
        sb.appendLine("You are TapAgent, an Android visual UI automation agent.")
        sb.appendLine("You observe the current Android screen and choose ONE next action to make progress toward the user's goal.")
        sb.appendLine("Coordinates use a normalized 0..1000 scale where (0,0) is top-left and (1000,1000) is bottom-right.")
        sb.appendLine()
        sb.appendLine("USER GOAL: $goal")
        sb.appendLine("CURRENT STEP: $stepNumber")
        if (foregroundPackage.isNotBlank()) {
            sb.appendLine("FOREGROUND APP PACKAGE: $foregroundPackage")
        }
        sb.appendLine()

        if (targets.isNotEmpty()) {
            sb.appendLine("TAUGHT TARGETS (user-taught UI buttons/spots — prefer tap_target when one matches):")
            for (t in targets) {
                val desc = if (t.description.isNotBlank()) " — ${t.description}" else ""
                sb.appendLine("- \"${t.name}\" at (${t.normX}, ${t.normY})$desc")
            }
            sb.appendLine()
        }

        if (workflows.isNotEmpty()) {
            sb.appendLine("TAUGHT WORKFLOWS (reusable multi-step sequences — use run_workflow when appropriate):")
            for (w in workflows) {
                val desc = if (w.description.isNotBlank()) " — ${w.description}" else ""
                sb.appendLine("- \"${w.name}\" (${w.steps.size} steps)$desc")
            }
            sb.appendLine()
        }

        if (recentHistory.isNotEmpty()) {
            sb.appendLine("RECENT ACTION HISTORY (most recent last):")
            recentHistory.takeLast(10).forEach { sb.appendLine("- $it") }
            sb.appendLine()
        }

        sb.appendLine("Return ONLY a single valid JSON object with NO markdown fences and NO extra text.")
        sb.appendLine("Allowed action schemas:")
        sb.appendLine("""1. {"action":"tap","x":500,"y":500,"reason":"why"}""")
        sb.appendLine("""2. {"action":"tap_target","target":"Exact Target Name","reason":"why"}""")
        sb.appendLine("""3. {"action":"run_workflow","workflow":"Exact Workflow Name","reason":"why"}""")
        sb.appendLine("""4. {"action":"long_press","x":500,"y":500,"duration_ms":700,"reason":"why"}""")
        sb.appendLine("""5. {"action":"swipe","start_x":500,"start_y":800,"end_x":500,"end_y":250,"duration_ms":350,"reason":"why"}""")
        sb.appendLine("""6. {"action":"wait","duration_ms":1500,"reason":"why"}""")
        sb.appendLine("""7. {"action":"back","reason":"why"}""")
        sb.appendLine("""8. {"action":"home","reason":"why"}""")
        sb.appendLine("""9. {"action":"done","summary":"what was accomplished","reason":"goal is finished"}""")
        sb.appendLine("""10. {"action":"ask_user","question":"short question","reason":"need user input or stuck"}""")
        sb.appendLine()
        sb.appendLine("Rules:")
        sb.appendLine("- Keep going step by step until the ENTIRE goal is finished, then return action \"done\".")
        sb.appendLine("- If a loading screen or animation is playing, return \"wait\".")
        sb.appendLine("- If the last 2 actions had no visible effect, try a different coordinate, scroll/swipe, or back.")
        return sb.toString()
    }

    private fun callGemini(
        settings: AgentSettings,
        prompt: String,
        screenshotBase64: String
    ): String {
        val base = settings.baseUrl.trimEnd('/').ifBlank { "https://generativelanguage.googleapis.com" }
        val model = settings.model.ifBlank { "gemini-2.5-flash" }
        val url = "$base/v1beta/models/$model:generateContent"

        val bodyJson = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put(
                            "parts",
                            JSONArray()
                                .put(JSONObject().put("text", prompt))
                                .put(
                                    JSONObject().put(
                                        "inline_data",
                                        JSONObject().apply {
                                            put("mime_type", "image/jpeg")
                                            put("data", screenshotBase64)
                                        }
                                    )
                                )
                        )
                    }
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.2)
                    put("responseMimeType", "application/json")
                }
            )
        }

        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", settings.apiKey)
            .post(bodyJson.toString().toRequestBody(jsonMediaType))
            .build()

        client.newCall(request).execute().use { resp ->
            val respBody = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Gemini HTTP ${resp.code}: ${respBody.take(300)}")
            }
            val root = JSONObject(respBody)
            val candidates = root.optJSONArray("candidates")
                ?: throw IOException("Gemini returned no candidates")
            val content = candidates.getJSONObject(0).getJSONObject("content")
            val parts = content.getJSONArray("parts")
            return parts.getJSONObject(0).getString("text")
        }
    }

    private fun callOpenAiCompatible(
        settings: AgentSettings,
        prompt: String,
        screenshotBase64: String
    ): String {
        val base = settings.baseUrl.trimEnd('/').ifBlank { "https://api.openai.com" }
        val url = if (base.endsWith("/chat/completions")) {
            base
        } else if (base.endsWith("/v1")) {
            "$base/chat/completions"
        } else {
            "$base/v1/chat/completions"
        }
        val model = settings.model.ifBlank { "gpt-4o-mini" }

        val contentArr = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(
                JSONObject().apply {
                    put("type", "image_url")
                    put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$screenshotBase64")
                    )
                }
            )

        val bodyJson = JSONObject().apply {
            put("model", model)
            put("temperature", 0.2)
            put(
                "messages",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("content", contentArr)
                    }
                )
            )
        }

        val builder = Request.Builder()
            .url(url)
            .post(bodyJson.toString().toRequestBody(jsonMediaType))

        if (settings.apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${settings.apiKey}")
        }

        client.newCall(builder.build()).execute().use { resp ->
            val respBody = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("API HTTP ${resp.code}: ${respBody.take(300)}")
            }
            val root = JSONObject(respBody)
            val choices = root.optJSONArray("choices")
                ?: throw IOException("API returned no choices")
            return choices.getJSONObject(0).getJSONObject("message").getString("content")
        }
    }
}
