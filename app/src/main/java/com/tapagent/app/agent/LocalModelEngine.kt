package com.tapagent.app.agent

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.tapagent.app.data.AgentAction
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/**
 * Application-wide on-device LLM/VLM engine powered by LiteRT-LM.
 * Runs 100% locally on the Android phone (GPU with automatic CPU fallback)
 * with zero cloud calls, zero API keys, and zero rate limits.
 *
 * Follows LiteRT-LM lifecycle mandates:
 * - Single-thread background executor owns all initialize/inference/close calls.
 * - Engine is stored only after initialize() succeeds and closed at most once.
 */
object LocalModelEngine {

    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val mutex = Mutex()

    private var engine: Engine? = null
    private var loadedPath: String = ""
    private var loadedBackendLabel: String = ""
    private var visionEnabled: Boolean = false

    fun currentStatus(): String {
        val e = engine
        return if (e != null && loadedPath.isNotBlank()) {
            "Loaded: ${File(loadedPath).name} ($loadedBackendLabel)"
        } else {
            "Not loaded"
        }
    }

    suspend fun ensureLoaded(
        context: Context,
        modelPath: String,
        useGpu: Boolean,
        onStatus: ((String) -> Unit)? = null
    ): Pair<Boolean, String> = withContext(dispatcher) {
        mutex.withLock {
            val file = File(modelPath)
            if (modelPath.isBlank() || !file.exists() || file.length() < 1024L) {
                return@withLock false to "Local model file not found. Download or pick a .litertlm model first."
            }

            if (engine != null && loadedPath == modelPath) {
                return@withLock true to "Ready: ${file.name} ($loadedBackendLabel)"
            }

            releaseLocked()

            val cacheDir = context.applicationContext.cacheDir.absolutePath
            val supportsVision = file.name.contains("gemma", ignoreCase = true) ||
                file.name.contains("vl", ignoreCase = true) ||
                file.name.contains("vision", ignoreCase = true)

            // Try GPU first if requested, then cleanly fall back to CPU
            val attempts = mutableListOf<Pair<String, EngineConfig>>()
            if (useGpu) {
                if (supportsVision) {
                    attempts.add(
                        "GPU+Vision" to EngineConfig(
                            modelPath = modelPath,
                            backend = Backend.GPU(),
                            visionBackend = Backend.GPU(),
                            cacheDir = cacheDir
                        )
                    )
                }
                attempts.add(
                    "GPU" to EngineConfig(
                        modelPath = modelPath,
                        backend = Backend.GPU(),
                        cacheDir = cacheDir
                    )
                )
            }
            if (supportsVision) {
                attempts.add(
                    "CPU+Vision" to EngineConfig(
                        modelPath = modelPath,
                        backend = Backend.CPU(),
                        visionBackend = Backend.CPU(),
                        cacheDir = cacheDir
                    )
                )
            }
            attempts.add(
                "CPU" to EngineConfig(
                    modelPath = modelPath,
                    backend = Backend.CPU(),
                    cacheDir = cacheDir
                )
            )

            var lastError: Throwable? = null
            for ((label, cfg) in attempts) {
                onStatus?.invoke("Loading ${file.name} ($label)...")
                try {
                    val candidate = Engine(cfg)
                    candidate.initialize()
                    engine = candidate
                    loadedPath = modelPath
                    loadedBackendLabel = label
                    visionEnabled = label.contains("Vision")
                    return@withLock true to "Loaded ${file.name} on $label"
                } catch (t: Throwable) {
                    lastError = t
                    // Do NOT close an engine whose initialize() threw
                }
            }

            false to "Failed to load model: ${lastError?.message ?: "Unknown error"}"
        }
    }

    suspend fun decideNextAction(
        context: Context,
        modelPath: String,
        useGpu: Boolean,
        prompt: String,
        imageFilePath: String,
        onStatus: ((String) -> Unit)? = null
    ): AgentAction {
        val (ok, msg) = ensureLoaded(context, modelPath, useGpu, onStatus)
        if (!ok) {
            throw IllegalStateException(msg)
        }

        return withContext(dispatcher) {
            mutex.withLock {
                val activeEngine = checkNotNull(engine) { "Local engine not initialized" }
                onStatus?.invoke("Thinking locally ($loadedBackendLabel)...")

                val convConfig = ConversationConfig(
                    systemInstruction = Contents.of(
                        "You are TapAgent, an on-device Android UI automation agent. Reply ONLY with a single valid JSON object."
                    ),
                    samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = 0.2)
                )

                val rawReply = activeEngine.createConversation(convConfig).use { conversation ->
                    val contents = if (visionEnabled && File(imageFilePath).exists()) {
                        Contents.of(
                            Content.ImageFile(imageFilePath),
                            Content.Text(prompt)
                        )
                    } else {
                        Contents.of(Content.Text(prompt))
                    }
                    conversation.sendMessage(contents).toString()
                }

                ActionParser.parse(rawReply)
            }
        }
    }

    suspend fun chat(
        context: Context,
        modelPath: String,
        useGpu: Boolean,
        userMessage: String,
        onStatus: ((String) -> Unit)? = null
    ): Pair<Boolean, String> {
        val (ok, msg) = ensureLoaded(context, modelPath, useGpu, onStatus)
        if (!ok) return false to msg

        return withContext(dispatcher) {
            mutex.withLock {
                try {
                    val activeEngine = checkNotNull(engine)
                    onStatus?.invoke("Generating locally ($loadedBackendLabel)...")
                    val convConfig = ConversationConfig(
                        systemInstruction = Contents.of(
                            "You are a helpful, fun local AI assistant running completely offline on the user's Android phone."
                        ),
                        samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.7)
                    )
                    val reply = activeEngine.createConversation(convConfig).use { conv ->
                        conv.sendMessage(Contents.of(Content.Text(userMessage))).toString()
                    }
                    true to reply.trim()
                } catch (t: Throwable) {
                    false to (t.message ?: t.javaClass.simpleName)
                }
            }
        }
    }

    suspend fun release() = withContext(dispatcher) {
        mutex.withLock {
            releaseLocked()
        }
    }

    private fun releaseLocked() {
        val current = engine
        engine = null
        loadedPath = ""
        loadedBackendLabel = ""
        visionEnabled = false
        if (current != null) {
            runCatching { current.close() }
        }
    }
}
