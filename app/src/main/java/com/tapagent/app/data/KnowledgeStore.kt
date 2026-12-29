package com.tapagent.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Pure JSON codec for TaughtTarget and TaughtWorkflow (easy to unit-test on JVM).
 */
object KnowledgeJsonCodec {
    fun encodeTargets(targets: List<TaughtTarget>): String {
        val arr = JSONArray()
        for (t in targets) {
            arr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("name", t.name)
                    put("description", t.description)
                    put("normX", t.normX)
                    put("normY", t.normY)
                    put("packageName", t.packageName)
                    put("createdAt", t.createdAt)
                }
            )
        }
        return arr.toString(2)
    }

    fun decodeTargets(json: String): List<TaughtTarget> {
        if (json.isBlank()) return emptyList()
        val arr = JSONArray(json)
        val result = mutableListOf<TaughtTarget>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            result.add(
                TaughtTarget(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    description = o.optString("description"),
                    normX = o.optInt("normX", 500),
                    normY = o.optInt("normY", 500),
                    packageName = o.optString("packageName"),
                    createdAt = o.optLong("createdAt", 0L)
                )
            )
        }
        return result
    }

    fun encodeWorkflows(workflows: List<TaughtWorkflow>): String {
        val arr = JSONArray()
        for (w in workflows) {
            val stepsArr = JSONArray()
            for (s in w.steps) {
                stepsArr.put(
                    JSONObject().apply {
                        put("type", s.type.name)
                        put("normX", s.normX)
                        put("normY", s.normY)
                        put("endNormX", s.endNormX)
                        put("endNormY", s.endNormY)
                        put("targetName", s.targetName)
                        put("durationMs", s.durationMs)
                        put("delayAfterMs", s.delayAfterMs)
                        put("label", s.label)
                    }
                )
            }
            arr.put(
                JSONObject().apply {
                    put("id", w.id)
                    put("name", w.name)
                    put("description", w.description)
                    put("steps", stepsArr)
                    put("packageName", w.packageName)
                    put("createdAt", w.createdAt)
                }
            )
        }
        return arr.toString(2)
    }

    fun decodeWorkflows(json: String): List<TaughtWorkflow> {
        if (json.isBlank()) return emptyList()
        val arr = JSONArray(json)
        val result = mutableListOf<TaughtWorkflow>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val stepsArr = o.optJSONArray("steps") ?: JSONArray()
            val steps = mutableListOf<WorkflowStep>()
            for (j in 0 until stepsArr.length()) {
                val s = stepsArr.getJSONObject(j)
                val type = runCatching { WorkflowStepType.valueOf(s.optString("type", "TAP")) }
                    .getOrDefault(WorkflowStepType.TAP)
                steps.add(
                    WorkflowStep(
                        type = type,
                        normX = s.optInt("normX", 500),
                        normY = s.optInt("normY", 500),
                        endNormX = s.optInt("endNormX", 500),
                        endNormY = s.optInt("endNormY", 500),
                        targetName = s.optString("targetName"),
                        durationMs = s.optLong("durationMs", 100L),
                        delayAfterMs = s.optLong("delayAfterMs", 400L),
                        label = s.optString("label")
                    )
                )
            }
            result.add(
                TaughtWorkflow(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    description = o.optString("description"),
                    steps = steps,
                    packageName = o.optString("packageName"),
                    createdAt = o.optLong("createdAt", 0L)
                )
            )
        }
        return result
    }
}

/**
 * Persistent on-device store for taught targets, workflows, and agent settings.
 */
class KnowledgeStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("tapagent_settings", Context.MODE_PRIVATE)
    private val targetsFile = File(appContext.filesDir, "taught_targets.json")
    private val workflowsFile = File(appContext.filesDir, "taught_workflows.json")

    @Synchronized
    fun getTargets(): List<TaughtTarget> {
        if (!targetsFile.exists()) return emptyList()
        return runCatching { KnowledgeJsonCodec.decodeTargets(targetsFile.readText()) }
            .getOrDefault(emptyList())
    }

    @Synchronized
    fun saveTarget(target: TaughtTarget) {
        val current = getTargets().filterNot { it.id == target.id || it.name.equals(target.name, ignoreCase = true) }
        targetsFile.writeText(KnowledgeJsonCodec.encodeTargets(current + target))
    }

    @Synchronized
    fun deleteTarget(id: String) {
        val updated = getTargets().filterNot { it.id == id }
        targetsFile.writeText(KnowledgeJsonCodec.encodeTargets(updated))
    }

    @Synchronized
    fun findTargetByName(name: String): TaughtTarget? {
        return getTargets().firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
    }

    @Synchronized
    fun getWorkflows(): List<TaughtWorkflow> {
        if (!workflowsFile.exists()) return emptyList()
        return runCatching { KnowledgeJsonCodec.decodeWorkflows(workflowsFile.readText()) }
            .getOrDefault(emptyList())
    }

    @Synchronized
    fun saveWorkflow(workflow: TaughtWorkflow) {
        val current = getWorkflows().filterNot { it.id == workflow.id || it.name.equals(workflow.name, ignoreCase = true) }
        workflowsFile.writeText(KnowledgeJsonCodec.encodeWorkflows(current + workflow))
    }

    @Synchronized
    fun deleteWorkflow(id: String) {
        val updated = getWorkflows().filterNot { it.id == id }
        workflowsFile.writeText(KnowledgeJsonCodec.encodeWorkflows(updated))
    }

    @Synchronized
    fun findWorkflowByName(name: String): TaughtWorkflow? {
        return getWorkflows().firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
    }

    fun getSettings(): AgentSettings {
        val providerName = prefs.getString("provider", AiProvider.GEMINI.name) ?: AiProvider.GEMINI.name
        val provider = runCatching { AiProvider.valueOf(providerName) }.getOrDefault(AiProvider.GEMINI)
        return AgentSettings(
            provider = provider,
            apiKey = prefs.getString("apiKey", "") ?: "",
            model = prefs.getString("model", "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite",
            baseUrl = prefs.getString("baseUrl", "https://generativelanguage.googleapis.com")
                ?: "https://generativelanguage.googleapis.com",
            stepDelayMs = prefs.getLong("stepDelayMs", 1400L).coerceIn(300L, 15000L),
            maxSteps = prefs.getInt("maxSteps", 35).coerceIn(1, 500),
            drawGridForAi = prefs.getBoolean("drawGridForAi", true),
            showTapIndicators = prefs.getBoolean("showTapIndicators", true),
            localModelPath = prefs.getString("localModelPath", "") ?: "",
            localUseGpu = prefs.getBoolean("localUseGpu", true)
        )
    }

    fun saveSettings(settings: AgentSettings) {
        prefs.edit()
            .putString("provider", settings.provider.name)
            .putString("apiKey", settings.apiKey.trim())
            .putString("model", settings.model.trim())
            .putString("baseUrl", settings.baseUrl.trim())
            .putLong("stepDelayMs", settings.stepDelayMs)
            .putInt("maxSteps", settings.maxSteps)
            .putBoolean("drawGridForAi", settings.drawGridForAi)
            .putBoolean("showTapIndicators", settings.showTapIndicators)
            .putString("localModelPath", settings.localModelPath.trim())
            .putBoolean("localUseGpu", settings.localUseGpu)
            .apply()
    }
}
