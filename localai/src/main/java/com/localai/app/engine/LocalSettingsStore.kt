package com.localai.app.engine

import android.content.Context
import java.security.SecureRandom

data class LocalAiConfig(
    val modelPath: String = "",
    val useGpu: Boolean = true,
    val serverPort: Int = 8080,
    val localApiKey: String = "",
    val systemPrompt: String = "You are LocalAI, a helpful, creative, and fast AI running 100% offline on the user's Android phone."
)

class LocalSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("localai_prefs", Context.MODE_PRIVATE)

    fun load(): LocalAiConfig {
        var key = prefs.getString("localApiKey", "") ?: ""
        if (key.isBlank()) {
            key = generateLocalKey()
            prefs.edit().putString("localApiKey", key).apply()
        }
        return LocalAiConfig(
            modelPath = prefs.getString("modelPath", "") ?: "",
            useGpu = prefs.getBoolean("useGpu", true),
            serverPort = prefs.getInt("serverPort", 8080).coerceIn(1024, 65535),
            localApiKey = key,
            systemPrompt = prefs.getString(
                "systemPrompt",
                "You are LocalAI, a helpful, creative, and fast AI running 100% offline on the user's Android phone."
            ) ?: "You are LocalAI, a helpful, creative, and fast AI running 100% offline on the user's Android phone."
        )
    }

    fun save(config: LocalAiConfig) {
        prefs.edit()
            .putString("modelPath", config.modelPath.trim())
            .putBoolean("useGpu", config.useGpu)
            .putInt("serverPort", config.serverPort.coerceIn(1024, 65535))
            .putString("localApiKey", config.localApiKey.trim())
            .putString("systemPrompt", config.systemPrompt.trim())
            .apply()
    }

    fun regenerateKey(): String {
        val newKey = generateLocalKey()
        prefs.edit().putString("localApiKey", newKey).apply()
        return newKey
    }

    private fun generateLocalKey(): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        val rnd = SecureRandom()
        val sb = StringBuilder("local-")
        repeat(16) { sb.append(chars[rnd.nextInt(chars.length)]) }
        return sb.toString()
    }
}
