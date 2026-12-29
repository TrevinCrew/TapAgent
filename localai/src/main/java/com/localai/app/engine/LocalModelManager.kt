package com.localai.app.engine

import android.content.Context
import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

data class LocalModelSpec(
    val id: String,
    val title: String,
    val fileName: String,
    val downloadUrl: String,
    val approxSizeLabel: String,
    val supportsVision: Boolean
)

object LocalModelManager {

    val CATALOG = listOf(
        LocalModelSpec(
            id = "gemma-4-e4b",
            title = "Gemma 4 E4B (Smartest Vision + Agent)",
            fileName = "gemma-4-E4B-it.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
            approxSizeLabel = "3.5 GB",
            supportsVision = true
        ),
        LocalModelSpec(
            id = "gemma-4-e2b",
            title = "Gemma 4 E2B (Faster Vision + Agent)",
            fileName = "gemma-4-E2B-it.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
            approxSizeLabel = "2.4 GB",
            supportsVision = true
        ),
        LocalModelSpec(
            id = "qwen3.5-4b",
            title = "Qwen3.5 4B (Smart Offline Chat)",
            fileName = "Qwen3.5-4B_mixed_int4.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3.5-4B/resolve/main/Qwen3.5-4B_mixed_int4.litertlm",
            approxSizeLabel = "2.7 GB",
            supportsVision = false
        ),
        LocalModelSpec(
            id = "qwen3-0.6b",
            title = "Qwen3 0.6B (Fast Mini Chat)",
            fileName = "Qwen3-0.6B.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm",
            approxSizeLabel = "614 MB",
            supportsVision = false
        )
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun modelsDir(context: Context): File {
        val base = context.getExternalFilesDir("models") ?: File(context.filesDir, "models")
        if (!base.exists()) base.mkdirs()
        return base
    }

    fun listDownloadedModels(context: Context): List<File> {
        return modelsDir(context)
            .listFiles { f -> f.isFile && f.name.endsWith(".litertlm", ignoreCase = true) && f.length() > 1_000_000L }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun download(
        context: Context,
        spec: LocalModelSpec,
        isCancelled: () -> Boolean,
        onProgress: (downloadedMb: Long, totalMb: Long, percent: Int) -> Unit
    ): File {
        val target = File(modelsDir(context), spec.fileName)
        if (target.exists() && target.length() > 100_000_000L) {
            val mb = target.length() / (1024L * 1024L)
            onProgress(mb, mb, 100)
            return target
        }

        val part = File(modelsDir(context), "${spec.fileName}.part")
        if (part.exists()) part.delete()

        val req = Request.Builder().url(spec.downloadUrl).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Download failed: HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("Empty response")
            val totalBytes = body.contentLength()
            val totalMb = if (totalBytes > 0L) totalBytes / (1024L * 1024L) else 0L

            body.byteStream().use { input ->
                FileOutputStream(part).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var downloaded = 0L
                    var lastReport = 0L
                    while (true) {
                        if (isCancelled()) {
                            part.delete()
                            throw IOException("Download cancelled")
                        }
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 250L) {
                            lastReport = now
                            val dlMb = downloaded / (1024L * 1024L)
                            val pct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                            onProgress(dlMb, totalMb, pct)
                        }
                    }
                    output.flush()
                }
            }
        }

        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        val finalMb = target.length() / (1024L * 1024L)
        onProgress(finalMb, finalMb, 100)
        return target
    }

    fun importFromUri(context: Context, uri: Uri, suggestedName: String): File {
        val safeName = suggestedName.ifBlank { "custom_model.litertlm" }
            .let { if (it.endsWith(".litertlm", ignoreCase = true)) it else "$it.litertlm" }
        val target = File(modelsDir(context), safeName)
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: throw IOException("Could not open selected file")
        return target
    }
}
