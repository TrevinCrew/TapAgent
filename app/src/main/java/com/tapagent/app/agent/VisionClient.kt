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
 * Vision LLM client supporting Google Gemini API (with automatic high-demand retry
 * and multi-model failover) and any OpenAI-compatible multimodal endpoint.
 */
class VisionClient {

    companion object {
        const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"

        val GEMINI_FALLBACK_MODELS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.6-flash",
            "gemini-3.8-flash",
            "gemini-omni-1.2-flash"
        )
    }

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
        stepNumber: Int,
        onStatus: ((String) -> Unit)? = null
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
            AiProvider.GEMINI -> callGeminiWithFailover(settings, prompt, screenshotBase64, onStatus)
            AiProvider.OPENAI_COMPATIBLE -> callOpenAiCompatibleWithRetry(settings, prompt, screenshotBase64, onStatus)
            AiProvider.ON_DEVICE -> throw IllegalStateException("Use LocalModelEngine for ON_DEVICE provider")
        }
        return ActionParser.parse(rawResponse)
    }

    /**
     * Fetches the live list of generateContent-capable Gemini models available
     * on the user's API key, with curated defaults as fallback.
     */
    fun listAvailableGeminiModels(settings: AgentSettings): List<String> {
        if (settings.apiKey.isBlank()) return GEMINI_FALLBACK_MODELS
        return try {
            val base = settings.baseUrl.trimEnd('/').ifBlank { "https://generativelanguage.googleapis.com" }
            val req = Request.Builder()
                .url("$base/v1beta/models?pageSize=100")
                .header("x-goog-api-key", settings.apiKey.trim())
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return GEMINI_FALLBACK_MODELS
                val arr = JSONObject(body).optJSONArray("models") ?: return GEMINI_FALLBACK_MODELS
                val found = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    val name = m.optString("name").removePrefix("models/")
                    val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                    val isTextVision = name.startsWith("gemini-") &&
                        methods.contains("generateContent") &&
                        !name.contains("embedding") &&
                        !name.contains("tts") &&
                        !name.contains("image") &&
                        !name.contains("transcribe") &&
                        !name.contains("live")
                    if (isTextVision) {
                        found.add(name)
                    }
                }
                if (found.isEmpty()) {
                    GEMINI_FALLBACK_MODELS
                } else {
                    // Put preferred fast Flash models at the top
                    val preferred = GEMINI_FALLBACK_MODELS.filter { it in found }
                    val others = found.filterNot { it in preferred }.sortedDescending()
                    preferred + others
                }
            }
        } catch (_: Throwable) {
            GEMINI_FALLBACK_MODELS
        }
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
                    val model = settings.model.ifBlank { DEFAULT_GEMINI_MODEL }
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
                AiProvider.ON_DEVICE -> {
                    true to "On-device mode active (${settings.localModelPath})"
                }
            }
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        }
    }

    internal fun buildPrompt(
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

    /**
     * Calls Gemini with automatic multi-model failover and exponential backoff
     * so transient 503 ("high demand") or 429 errors never kill a running task.
     */
    private fun callGeminiWithFailover(
        settings: AgentSettings,
        prompt: String,
        screenshotBase64: String,
        onStatus: ((String) -> Unit)?
    ): String {
        val base = settings.baseUrl.trimEnd('/').ifBlank { "https://generativelanguage.googleapis.com" }
        val primary = settings.model.trim().ifBlank { DEFAULT_GEMINI_MODEL }
        val candidateModels = (listOf(primary) + GEMINI_FALLBACK_MODELS).distinct()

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
                    put("responseMimeType", "application/json")
                }
            )
        }
        val payload = bodyJson.toString()

        var lastError: IOException? = null
        val backoffMs = longArrayOf(0L, 2500L, 5000L)

        for (round in backoffMs.indices) {
            if (backoffMs[round] > 0L) {
                onStatus?.invoke("Models busy — retrying in ${backoffMs[round] / 1000}s...")
                Thread.sleep(backoffMs[round])
            }

            for ((idx, model) in candidateModels.withIndex()) {
                val url = "$base/v1beta/models/$model:generateContent"
                val request = Request.Builder()
                    .url(url)
                    .header("x-goog-api-key", settings.apiKey.trim())
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()

                try {
                    client.newCall(request).execute().use { resp ->
                        val respBody = resp.body?.string().orEmpty()
                        if (resp.isSuccessful) {
                            val root = JSONObject(respBody)
                            val candidates = root.optJSONArray("candidates")
                                ?: throw IOException("Gemini ($model) returned no candidates")
                            val content = candidates.getJSONObject(0).getJSONObject("content")
                            val parts = content.getJSONArray("parts")
                            return parts.getJSONObject(0).getString("text")
                        }

                        val isRetryableOrFailover = resp.code in listOf(429, 500, 502, 503, 504, 404)
                        lastError = IOException("Gemini ($model) HTTP ${resp.code}: ${respBody.take(220)}")
                        if (!isRetryableOrFailover) {
                            throw lastError!!
                        }
                        if (idx + 1 < candidateModels.size) {
                            onStatus?.invoke("$model busy (${resp.code}) → trying ${candidateModels[idx + 1]}")
                        }
                    }
                } catch (ioe: IOException) {
                    lastError = ioe
                    if (ioe.message?.contains("HTTP 400") == true ||
                        ioe.message?.contains("HTTP 401") == true ||
                        ioe.message?.contains("HTTP 403") == true
                    ) {
                        throw ioe
                    }
                }
            }
        }
        throw lastError ?: IOException("All Gemini models failed after retries")
    }

    private fun callOpenAiCompatibleWithRetry(
        settings: AgentSettings,
        prompt: String,
        screenshotBase64: String,
        onStatus: ((String) -> Unit)?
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
        val payload = bodyJson.toString()

        val backoffMs = longArrayOf(0L, 2500L, 5000L)
        var lastError: IOException? = null
        for (wait in backoffMs) {
            if (wait > 0L) {
                onStatus?.invoke("API busy — retrying in ${wait / 1000}s...")
                Thread.sleep(wait)
            }
            val builder = Request.Builder()
                .url(url)
                .post(payload.toRequestBody(jsonMediaType))
            if (settings.apiKey.isNotBlank()) {
                builder.header("Authorization", "Bearer ${settings.apiKey.trim()}")
            }
            client.newCall(builder.build()).execute().use { resp ->
                val respBody = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val root = JSONObject(respBody)
                    val choices = root.optJSONArray("choices")
                        ?: throw IOException("API returned no choices")
                    return choices.getJSONObject(0).getJSONObject("message").getString("content")
                }
                lastError = IOException("API HTTP ${resp.code}: ${respBody.take(220)}")
                if (resp.code !in listOf(429, 500, 502, 503, 504)) {
                    throw lastError!!
                }
            }
        }
        throw lastError ?: IOException("API failed after retries")
    }
}
