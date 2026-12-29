package com.localai.app.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.localai.app.R
import com.localai.app.engine.LocalInferenceEngine
import com.localai.app.engine.LocalSettingsStore
import com.localai.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * Foreground service hosting an OpenAI-compatible HTTP server on 127.0.0.1:<port>
 * authenticated with the user's Local API Key.
 *
 * Allows TapAgent (or any other app on the phone) to send text + base64 screenshot
 * requests to the on-device LiteRT-LM model completely offline.
 */
class LocalApiServerService : Service() {

    companion object {
        const val ACTION_START = "com.localai.app.action.START_SERVER"
        const val ACTION_STOP = "com.localai.app.action.STOP_SERVER"
        private const val CHANNEL_ID = "localai_server_channel"
        private const val NOTIF_ID = 2001

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var activePort: Int = 8080
            private set

        @Volatile
        var requestCount: Int = 0
            private set

        @Volatile
        var lastRequestSummary: String = "Waiting for requests..."
            private set

        fun start(context: Context) {
            val intent = Intent(context, LocalApiServerService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, LocalApiServerService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var store: LocalSettingsStore
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = LocalSettingsStore(this)
        val cfg = store.load()
        activePort = cfg.serverPort
        startForegroundNotif(cfg.serverPort)
        startHttpLoop(cfg.serverPort)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        acceptJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
        super.onDestroy()
    }

    private fun startForegroundNotif(port: Int) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "LocalAI Server", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, LocalApiServerService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_localai_launcher)
            .setContentTitle("LocalAI Server Active (127.0.0.1:$port)")
            .setContentText("Ready for TapAgent & local apps — 100% offline")
            .setContentIntent(openIntent)
            .addAction(0, "Stop Server", stopIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startHttpLoop(port: Int) {
        acceptJob = scope.launch {
            try {
                val ss = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                isRunning = true
                lastRequestSummary = "Listening on http://127.0.0.1:$port/v1"

                while (isActive && !ss.isClosed) {
                    val socket = try {
                        ss.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    launch { handleClient(socket) }
                }
            } catch (t: Throwable) {
                isRunning = false
                lastRequestSummary = "Server error: ${t.message}"
                stopSelf()
            }
        }
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 120_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            val headerBytes = readUntilHeadersEnd(input) ?: return
            val headerText = String(headerBytes, StandardCharsets.UTF_8)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return

            val reqLine = lines[0].split(" ")
            if (reqLine.size < 2) return
            val method = reqLine[0].uppercase()
            val path = reqLine[1].substringBefore("?")

            val headers = mutableMapOf<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase()] =
                        lines[i].substring(idx + 1).trim()
                }
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val bodyBytes = if (contentLength > 0) readExactBytes(input, contentLength) else ByteArray(0)
            val bodyStr = String(bodyBytes, StandardCharsets.UTF_8)

            val cfg = store.load()

            // Health endpoint requires no auth
            if (method == "GET" && (path == "/health" || path == "/")) {
                val health = JSONObject()
                    .put("status", "ok")
                    .put("model", LocalInferenceEngine.currentModelName())
                    .put("engine", LocalInferenceEngine.currentStatus())
                writeJson(output, 200, "OK", health.toString())
                return
            }

            // Validate Local API Key if configured
            if (cfg.localApiKey.isNotBlank()) {
                val auth = headers["authorization"].orEmpty()
                val provided = when {
                    auth.startsWith("Bearer ", ignoreCase = true) -> auth.substring(7).trim()
                    else -> headers["x-api-key"].orEmpty().trim()
                }
                if (provided != cfg.localApiKey) {
                    val err = JSONObject().put(
                        "error",
                        JSONObject().put("message", "Invalid Local API Key. Copy your key from the LocalAI app.")
                    )
                    writeJson(output, 401, "Unauthorized", err.toString())
                    return
                }
            }

            when {
                method == "GET" && path == "/v1/models" -> {
                    val modelId = LocalInferenceEngine.currentModelName().ifBlank { "local-model" }
                    val resp = JSONObject()
                        .put("object", "list")
                        .put(
                            "data",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", modelId)
                                    .put("object", "model")
                                    .put("owned_by", "localai-on-device")
                            )
                        )
                    writeJson(output, 200, "OK", resp.toString())
                }

                method == "POST" && (path == "/v1/chat/completions" || path == "/chat/completions") -> {
                    requestCount++
                    lastRequestSummary = "Request #$requestCount running..."
                    try {
                        val reqJson = JSONObject(bodyStr)
                        val temp = reqJson.optDouble("temperature", 0.2)
                        val messages = reqJson.optJSONArray("messages") ?: JSONArray()

                        val sysSb = StringBuilder()
                        val userSb = StringBuilder()
                        var imagePath: String? = null

                        for (i in 0 until messages.length()) {
                            val m = messages.getJSONObject(i)
                            val role = m.optString("role", "user")
                            val contentVal = m.opt("content")
                            if (contentVal is String) {
                                if (role == "system") sysSb.appendLine(contentVal)
                                else userSb.appendLine(contentVal)
                            } else if (contentVal is JSONArray) {
                                for (j in 0 until contentVal.length()) {
                                    val part = contentVal.getJSONObject(j)
                                    when (part.optString("type")) {
                                        "text" -> {
                                            val t = part.optString("text")
                                            if (role == "system") sysSb.appendLine(t)
                                            else userSb.appendLine(t)
                                        }
                                        "image_url" -> {
                                            val urlObj = part.optJSONObject("image_url")
                                            val dataUrl = urlObj?.optString("url").orEmpty()
                                            if (dataUrl.contains("base64,")) {
                                                val b64 = dataUrl.substringAfter("base64,")
                                                val imgBytes = Base64.decode(b64, Base64.DEFAULT)
                                                val tmp = File(cacheDir, "localai_req_img.jpg")
                                                tmp.writeBytes(imgBytes)
                                                imagePath = tmp.absolutePath
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        val replyText = LocalInferenceEngine.completeOneShot(
                            context = this@LocalApiServerService,
                            modelPath = cfg.modelPath,
                            useGpu = cfg.useGpu,
                            systemPrompt = sysSb.toString().trim(),
                            userText = userSb.toString().trim(),
                            imageFilePath = imagePath,
                            temperature = temp
                        )

                        lastRequestSummary = "Served #$requestCount (${if (imagePath != null) "vision" else "text"})"

                        val resp = JSONObject()
                            .put("id", "localai-$requestCount")
                            .put("object", "chat.completion")
                            .put("created", System.currentTimeMillis() / 1000L)
                            .put("model", LocalInferenceEngine.currentModelName())
                            .put(
                                "choices",
                                JSONArray().put(
                                    JSONObject()
                                        .put("index", 0)
                                        .put(
                                            "message",
                                            JSONObject()
                                                .put("role", "assistant")
                                                .put("content", replyText)
                                        )
                                        .put("finish_reason", "stop")
                                )
                            )
                        writeJson(output, 200, "OK", resp.toString())
                    } catch (t: Throwable) {
                        lastRequestSummary = "Error on #$requestCount: ${t.message?.take(60)}"
                        val err = JSONObject().put(
                            "error",
                            JSONObject().put("message", t.message ?: t.javaClass.simpleName)
                        )
                        writeJson(output, 500, "Internal Server Error", err.toString())
                    }
                }

                else -> {
                    val err = JSONObject().put("error", JSONObject().put("message", "Not found: $path"))
                    writeJson(output, 404, "Not Found", err.toString())
                }
            }
        }
    }

    private fun readUntilHeadersEnd(input: BufferedInputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toByteArray()
            out.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) return out.toByteArray()
            if (out.size() > 64 * 1024) return null
        }
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        val data = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(data, offset, length - offset)
            if (n <= 0) break
            offset += n
        }
        return data
    }

    private fun writeJson(out: OutputStream, status: Int, reason: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(StandardCharsets.UTF_8))
        out.write(bytes)
        out.flush()
    }
}
