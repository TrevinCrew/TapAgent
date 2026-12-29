package com.localai.app.engine

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/**
 * Single-owner on-device LiteRT-LM inference engine for LocalAI.
 * Powers both the interactive multi-turn chat UI and the localhost API server
 * (so TapAgent can use your phone's local vision model over 127.0.0.1:8080).
 */
object LocalInferenceEngine {

    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val mutex = Mutex()

    private var engine: Engine? = null
    private var chatConversation: Conversation? = null
    private var loadedPath: String = ""
    private var loadedBackendLabel: String = ""
    private var visionEnabled: Boolean = false

    fun currentModelName(): String {
        return if (loadedPath.isNotBlank()) File(loadedPath).name else "none"
    }

    fun currentStatus(): String {
        return if (engine != null && loadedPath.isNotBlank()) {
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
                return@withLock false to "No .litertlm model file found. Download or pick a model first."
            }
            if (engine != null && loadedPath == modelPath) {
                return@withLock true to "Ready: ${file.name} ($loadedBackendLabel)"
            }

            releaseLocked()

            val cacheDir = context.applicationContext.cacheDir.absolutePath
            val supportsVision = file.name.contains("gemma", ignoreCase = true) ||
                file.name.contains("vl", ignoreCase = true) ||
                file.name.contains("vision", ignoreCase = true)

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
                }
            }
            false to "Failed to load model: ${lastError?.message ?: "Unknown error"}"
        }
    }

    /**
     * Multi-turn interactive chat for the LocalAI app UI.
     */
    suspend fun sendChatMessage(
        context: Context,
        modelPath: String,
        useGpu: Boolean,
        systemPrompt: String,
        userMessage: String,
        onStatus: ((String) -> Unit)? = null
    ): Pair<Boolean, String> {
        val (ok, msg) = ensureLoaded(context, modelPath, useGpu, onStatus)
        if (!ok) return false to msg

        return withContext(dispatcher) {
            mutex.withLock {
                try {
                    val activeEngine = checkNotNull(engine)
                    if (chatConversation == null) {
                        chatConversation = activeEngine.createConversation(
                            ConversationConfig(
                                systemInstruction = Contents.of(systemPrompt),
                                samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.7)
                            )
                        )
                    }
                    onStatus?.invoke("Thinking ($loadedBackendLabel)...")
                    val reply = checkNotNull(chatConversation)
                        .sendMessage(Contents.of(Content.Text(userMessage)))
                        .toString()
                    true to reply.trim()
                } catch (t: Throwable) {
                    false to (t.message ?: t.javaClass.simpleName)
                }
            }
        }
    }

    suspend fun resetChat() = withContext(dispatcher) {
        mutex.withLock {
            runCatching { chatConversation?.close() }
            chatConversation = null
        }
    }

    /**
     * One-shot multimodal completion for the localhost OpenAI-compatible API server
     * (used by TapAgent or any other local app).
     */
    suspend fun completeOneShot(
        context: Context,
        modelPath: String,
        useGpu: Boolean,
        systemPrompt: String,
        userText: String,
        imageFilePath: String? = null,
        temperature: Double = 0.2
    ): String {
        val (ok, msg) = ensureLoaded(context, modelPath, useGpu)
        if (!ok) throw IllegalStateException(msg)

        return withContext(dispatcher) {
            mutex.withLock {
                val activeEngine = checkNotNull(engine)
                val cfg = ConversationConfig(
                    systemInstruction = Contents.of(
                        systemPrompt.ifBlank {
                            "You are a precise Android UI automation agent. Output ONLY a single compact JSON object with no explanation or markdown."
                        }
                    ),
                    samplerConfig = SamplerConfig(
                        topK = 10,
                        topP = 0.85,
                        temperature = temperature.coerceIn(0.0, 1.0)
                    )
                )
                activeEngine.createConversation(cfg).use { conv ->
                    val contents = if (visionEnabled && !imageFilePath.isNullOrBlank() && File(imageFilePath).exists()) {
                        Contents.of(
                            Content.ImageFile(imageFilePath),
                            Content.Text(userText)
                        )
                    } else {
                        Contents.of(Content.Text(userText))
                    }
                    val raw = conv.sendMessage(contents).toString().trim()
                    // Strip any <thought>...</thought> blocks if emitted by reasoning models
                    raw.replace(Regex("<thought>[\\s\\S]*?</thought>", RegexOption.IGNORE_CASE), "").trim()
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
        runCatching { chatConversation?.close() }
        chatConversation = null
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
