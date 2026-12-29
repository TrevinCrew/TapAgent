package com.localai.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.localai.app.R
import com.localai.app.engine.LocalInferenceEngine
import com.localai.app.engine.LocalModelManager
import com.localai.app.engine.LocalModelSpec
import com.localai.app.engine.LocalSettingsStore
import com.localai.app.server.LocalApiServerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var store: LocalSettingsStore

    private lateinit var btnToggleServer: Button
    private lateinit var tvServerStatus: TextView
    private lateinit var etLocalKey: EditText
    private lateinit var btnCopyKey: Button
    private lateinit var btnRegenKey: Button

    private lateinit var tvModelStatus: TextView
    private lateinit var btnDownloadModel: Button
    private lateinit var btnPickModelFile: Button
    private lateinit var pbDownload: ProgressBar
    private lateinit var tvDownloadStatus: TextView
    private lateinit var cbUseGpu: CheckBox
    private lateinit var btnLoadModel: Button

    private lateinit var btnPersona: Button
    private lateinit var btnClearChat: Button
    private lateinit var tvChatHistory: TextView
    private lateinit var etChatInput: EditText
    private lateinit var btnSendChat: Button

    private var downloadJob: Job? = null
    @Volatile
    private var downloadCancelled: Boolean = false
    private val chatLog = StringBuilder()

    private val pickModelLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val name = queryDisplayName(uri) ?: "custom_model.litertlm"
        tvDownloadStatus.visibility = View.VISIBLE
        tvDownloadStatus.text = "Importing $name..."
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val imported = LocalModelManager.importFromUri(this@MainActivity, uri, name)
                val cfg = store.load().copy(modelPath = imported.absolutePath)
                store.save(cfg)
                withContext(Dispatchers.Main) {
                    tvDownloadStatus.text = "Imported ${imported.name}!"
                    refreshUi()
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    tvDownloadStatus.text = "Import failed: ${t.message}"
                }
            }
        }
    }

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = LocalSettingsStore(this)

        bindViews()
        loadInitialState()
        wireListeners()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun bindViews() {
        btnToggleServer = findViewById(R.id.btnToggleServer)
        tvServerStatus = findViewById(R.id.tvServerStatus)
        etLocalKey = findViewById(R.id.etLocalKey)
        btnCopyKey = findViewById(R.id.btnCopyKey)
        btnRegenKey = findViewById(R.id.btnRegenKey)

        tvModelStatus = findViewById(R.id.tvModelStatus)
        btnDownloadModel = findViewById(R.id.btnDownloadModel)
        btnPickModelFile = findViewById(R.id.btnPickModelFile)
        pbDownload = findViewById(R.id.pbDownload)
        tvDownloadStatus = findViewById(R.id.tvDownloadStatus)
        cbUseGpu = findViewById(R.id.cbUseGpu)
        btnLoadModel = findViewById(R.id.btnLoadModel)

        btnPersona = findViewById(R.id.btnPersona)
        btnClearChat = findViewById(R.id.btnClearChat)
        tvChatHistory = findViewById(R.id.tvChatHistory)
        etChatInput = findViewById(R.id.etChatInput)
        btnSendChat = findViewById(R.id.btnSendChat)
    }

    private fun loadInitialState() {
        var cfg = store.load()
        if (cfg.modelPath.isBlank()) {
            val existing = LocalModelManager.listDownloadedModels(this).firstOrNull()
            if (existing != null) {
                cfg = cfg.copy(modelPath = existing.absolutePath)
                store.save(cfg)
            }
        }
        etLocalKey.setText(cfg.localApiKey)
        cbUseGpu.isChecked = cfg.useGpu
        refreshUi()
    }

    private fun saveCurrentConfig() {
        val prev = store.load()
        store.save(
            prev.copy(
                localApiKey = etLocalKey.text.toString().trim(),
                useGpu = cbUseGpu.isChecked
            )
        )
    }

    private fun wireListeners() {
        btnCopyKey.setOnClickListener {
            saveCurrentConfig()
            val key = etLocalKey.text.toString().trim()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("LocalAI API Key", key))
            Toast.makeText(this, "Copied Local API Key!", Toast.LENGTH_SHORT).show()
        }

        btnRegenKey.setOnClickListener {
            val newKey = store.regenerateKey()
            etLocalKey.setText(newKey)
            Toast.makeText(this, "Generated new Local API Key", Toast.LENGTH_SHORT).show()
        }

        btnToggleServer.setOnClickListener {
            saveCurrentConfig()
            if (LocalApiServerService.isRunning) {
                LocalApiServerService.stop(this)
                btnToggleServer.postDelayed({ refreshUi() }, 300L)
            } else {
                val cfg = store.load()
                if (cfg.modelPath.isBlank() || !File(cfg.modelPath).exists()) {
                    Toast.makeText(this, "Download or pick a .litertlm model first!", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                LocalApiServerService.start(this)
                Toast.makeText(this, "LocalAI Server started on 127.0.0.1:${cfg.serverPort}", Toast.LENGTH_SHORT).show()
                btnToggleServer.postDelayed({ refreshUi() }, 350L)
            }
        }

        btnDownloadModel.setOnClickListener {
            if (downloadJob?.isActive == true) {
                downloadCancelled = true
                downloadJob?.cancel()
                btnDownloadModel.text = "Download Model"
                tvDownloadStatus.text = "Download cancelled."
                return@setOnClickListener
            }
            val labels = LocalModelManager.CATALOG.map { "${it.title} — ${it.approxSizeLabel}" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Download On-Device Model")
                .setItems(labels) { _, which ->
                    startDownload(LocalModelManager.CATALOG[which])
                }
                .show()
        }

        btnPickModelFile.setOnClickListener {
            val downloaded = LocalModelManager.listDownloadedModels(this)
            if (downloaded.isNotEmpty()) {
                val items = downloaded.map { "${it.name} (${it.length() / (1024L * 1024L)} MB)" } +
                    listOf("Browse phone storage (.litertlm)...")
                AlertDialog.Builder(this)
                    .setTitle("Select Local Model")
                    .setItems(items.toTypedArray()) { _, which ->
                        if (which < downloaded.size) {
                            val cfg = store.load().copy(modelPath = downloaded[which].absolutePath)
                            store.save(cfg)
                            refreshUi()
                        } else {
                            pickModelLauncher.launch(arrayOf("*/*"))
                        }
                    }
                    .show()
            } else {
                pickModelLauncher.launch(arrayOf("*/*"))
            }
        }

        btnLoadModel.setOnClickListener {
            saveCurrentConfig()
            val cfg = store.load()
            btnLoadModel.isEnabled = false
            btnLoadModel.text = "Loading..."
            tvModelStatus.text = "Loading model into memory (5–15s on first load)..."
            CoroutineScope(Dispatchers.IO).launch {
                val (ok, msg) = LocalInferenceEngine.ensureLoaded(
                    context = this@MainActivity,
                    modelPath = cfg.modelPath,
                    useGpu = cfg.useGpu
                ) { status ->
                    runOnUiThread { tvModelStatus.text = status }
                }
                withContext(Dispatchers.Main) {
                    btnLoadModel.isEnabled = true
                    btnLoadModel.text = "Preload Local Model"
                    Toast.makeText(this@MainActivity, if (ok) "✓ $msg" else "✗ $msg", Toast.LENGTH_LONG).show()
                    refreshUi()
                }
            }
        }

        btnPersona.setOnClickListener {
            val personas = arrayOf(
                "Helpful Assistant" to "You are LocalAI, a helpful, concise AI running 100% offline on Android.",
                "Fun Storyteller" to "You are a witty, imaginative storyteller running offline on the user's phone.",
                "Game Strategist" to "You are a sharp mobile game coach giving fast tips and strategies.",
                "Coding Buddy" to "You are a pragmatic developer assistant who gives clean, concise code answers."
            )
            AlertDialog.Builder(this)
                .setTitle("Choose LocalAI Persona")
                .setItems(personas.map { it.first }.toTypedArray()) { _, which ->
                    val cfg = store.load().copy(systemPrompt = personas[which].second)
                    store.save(cfg)
                    CoroutineScope(Dispatchers.IO).launch { LocalInferenceEngine.resetChat() }
                    Toast.makeText(this, "Persona: ${personas[which].first}", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        btnClearChat.setOnClickListener {
            chatLog.clear()
            tvChatHistory.text = "Chat cleared. Say hello to LocalAI!"
            CoroutineScope(Dispatchers.IO).launch { LocalInferenceEngine.resetChat() }
        }

        btnSendChat.setOnClickListener {
            val text = etChatInput.text?.toString()?.trim().orEmpty()
            if (text.isBlank()) return@setOnClickListener
            saveCurrentConfig()
            val cfg = store.load()
            if (cfg.modelPath.isBlank() || !File(cfg.modelPath).exists()) {
                Toast.makeText(this, "Download or pick a model above first!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            etChatInput.setText("")
            if (chatLog.isNotEmpty()) chatLog.append("\n\n")
            chatLog.append("You: $text\nLocalAI: ...")
            tvChatHistory.text = chatLog.toString()
            btnSendChat.isEnabled = false
            btnSendChat.text = "..."

            CoroutineScope(Dispatchers.IO).launch {
                val (ok, reply) = LocalInferenceEngine.sendChatMessage(
                    context = this@MainActivity,
                    modelPath = cfg.modelPath,
                    useGpu = cfg.useGpu,
                    systemPrompt = cfg.systemPrompt,
                    userMessage = text
                )
                withContext(Dispatchers.Main) {
                    btnSendChat.isEnabled = true
                    btnSendChat.text = "Send"
                    val base = chatLog.toString().removeSuffix("...")
                    chatLog.clear()
                    chatLog.append(base)
                    chatLog.append(if (ok) reply else "[Error] $reply")
                    tvChatHistory.text = chatLog.toString()
                    refreshUi()
                }
            }
        }
    }

    private fun startDownload(spec: LocalModelSpec) {
        downloadCancelled = false
        btnDownloadModel.text = "Cancel"
        pbDownload.visibility = View.VISIBLE
        pbDownload.progress = 0
        tvDownloadStatus.visibility = View.VISIBLE
        tvDownloadStatus.text = "Starting download: ${spec.title}..."

        downloadJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                val file = LocalModelManager.download(
                    context = this@MainActivity,
                    spec = spec,
                    isCancelled = { downloadCancelled }
                ) { dlMb, totalMb, pct ->
                    runOnUiThread {
                        pbDownload.progress = pct
                        tvDownloadStatus.text = "Downloading ${spec.fileName}: $dlMb / $totalMb MB ($pct%)"
                    }
                }
                val cfg = store.load().copy(modelPath = file.absolutePath)
                store.save(cfg)
                withContext(Dispatchers.Main) {
                    btnDownloadModel.text = "Download Model"
                    pbDownload.visibility = View.GONE
                    tvDownloadStatus.text = "✓ Downloaded ${file.name}! Ready to chat or start server."
                    refreshUi()
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    btnDownloadModel.text = "Download Model"
                    pbDownload.visibility = View.GONE
                    tvDownloadStatus.text = "✗ ${t.message ?: "Download failed"}"
                }
            }
        }
    }

    private fun refreshUi() {
        val cfg = store.load()
        val running = LocalApiServerService.isRunning
        btnToggleServer.text = if (running) {
            "Stop Local API Server (127.0.0.1:${cfg.serverPort})"
        } else {
            "Start Local API Server (127.0.0.1:${cfg.serverPort})"
        }
        tvServerStatus.text = if (running) {
            "● Running at http://127.0.0.1:${cfg.serverPort}/v1\n${LocalApiServerService.lastRequestSummary} (Total: ${LocalApiServerService.requestCount})"
        } else {
            "○ Server stopped — start it to let TapAgent use your phone's local model"
        }
        tvServerStatus.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.status_ok else R.color.text_secondary)
        )

        val f = if (cfg.modelPath.isNotBlank()) File(cfg.modelPath) else null
        if (f != null && f.exists()) {
            val mb = f.length() / (1024L * 1024L)
            tvModelStatus.text = "Model: ${f.name} ($mb MB)\nEngine: ${LocalInferenceEngine.currentStatus()}"
        } else {
            tvModelStatus.text = "No model yet. Tap 'Download Model' → pick Gemma 4 E2B (for TapAgent Vision + Chat) or Qwen3 0.6B (mini chat)."
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx)
        }
        return null
    }
}
