package com.tapagent.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tapagent.app.R
import com.tapagent.app.agent.LocalModelEngine
import com.tapagent.app.agent.ModelDownloader
import com.tapagent.app.agent.VisionClient
import com.tapagent.app.data.AgentSettings
import com.tapagent.app.data.AiProvider
import com.tapagent.app.data.KnowledgeStore
import com.tapagent.app.service.OverlayService
import com.tapagent.app.service.ScreenCaptureManager
import com.tapagent.app.service.TapAgentAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var store: KnowledgeStore
    private val visionClient = VisionClient()

    private lateinit var btnToggleOverlay: Button
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var btnGrantOverlay: Button
    private lateinit var btnGrantAccessibility: Button
    private lateinit var btnMediaProjection: Button

    private lateinit var rgProvider: RadioGroup
    private lateinit var rbGemini: RadioButton
    private lateinit var rbOpenAi: RadioButton
    private lateinit var rbOnDevice: RadioButton

    private lateinit var llRemoteSection: LinearLayout
    private lateinit var etApiKey: EditText
    private lateinit var etModel: EditText
    private lateinit var btnPickModel: Button
    private lateinit var etBaseUrl: EditText

    private lateinit var llOnDeviceSection: LinearLayout
    private lateinit var tvLocalModelStatus: TextView
    private lateinit var btnDownloadLocalModel: Button
    private lateinit var btnPickLocalFile: Button
    private lateinit var pbModelDownload: ProgressBar
    private lateinit var tvDownloadProgress: TextView
    private lateinit var cbLocalUseGpu: CheckBox

    private lateinit var etStepDelay: EditText
    private lateinit var etMaxSteps: EditText
    private lateinit var cbDrawGrid: CheckBox
    private lateinit var cbShowIndicators: CheckBox
    private lateinit var btnSaveSettings: Button
    private lateinit var btnTestApiKey: Button
    private lateinit var tvApiKeyTestResult: TextView

    private lateinit var etPlaygroundInput: EditText
    private lateinit var btnPlaygroundSend: Button
    private lateinit var tvPlaygroundReply: TextView
    private lateinit var tvLibrarySummary: TextView

    private var currentLocalModelPath: String = ""
    private var downloadJob: Job? = null
    @Volatile
    private var downloadCancelled: Boolean = false

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            ScreenCaptureManager.start(this, result.resultCode, result.data!!)
            Toast.makeText(this, "MediaProjection screen capture active", Toast.LENGTH_SHORT).show()
            refreshStatus()
        } else {
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickLocalModelLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val fileName = queryDisplayName(uri) ?: "custom_model.litertlm"
        tvDownloadProgress.visibility = View.VISIBLE
        tvDownloadProgress.text = "Importing $fileName..."
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val imported = ModelDownloader.importFromUri(this@MainActivity, uri, fileName)
                withContext(Dispatchers.Main) {
                    currentLocalModelPath = imported.absolutePath
                    store.saveSettings(readSettingsFromForm())
                    tvDownloadProgress.text = "Imported ${imported.name}!"
                    refreshLocalModelStatus()
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    tvDownloadProgress.text = "Import failed: ${t.message}"
                }
            }
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = KnowledgeStore(this)

        bindViews()
        loadSettingsIntoForm()
        wireListeners()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun bindViews() {
        btnToggleOverlay = findViewById(R.id.btnToggleOverlay)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        btnGrantOverlay = findViewById(R.id.btnGrantOverlay)
        btnGrantAccessibility = findViewById(R.id.btnGrantAccessibility)
        btnMediaProjection = findViewById(R.id.btnMediaProjection)

        rgProvider = findViewById(R.id.rgProvider)
        rbGemini = findViewById(R.id.rbGemini)
        rbOpenAi = findViewById(R.id.rbOpenAi)
        rbOnDevice = findViewById(R.id.rbOnDevice)

        llRemoteSection = findViewById(R.id.llRemoteSection)
        etApiKey = findViewById(R.id.etApiKey)
        etModel = findViewById(R.id.etModel)
        btnPickModel = findViewById(R.id.btnPickModel)
        etBaseUrl = findViewById(R.id.etBaseUrl)

        llOnDeviceSection = findViewById(R.id.llOnDeviceSection)
        tvLocalModelStatus = findViewById(R.id.tvLocalModelStatus)
        btnDownloadLocalModel = findViewById(R.id.btnDownloadLocalModel)
        btnPickLocalFile = findViewById(R.id.btnPickLocalFile)
        pbModelDownload = findViewById(R.id.pbModelDownload)
        tvDownloadProgress = findViewById(R.id.tvDownloadProgress)
        cbLocalUseGpu = findViewById(R.id.cbLocalUseGpu)

        etStepDelay = findViewById(R.id.etStepDelay)
        etMaxSteps = findViewById(R.id.etMaxSteps)
        cbDrawGrid = findViewById(R.id.cbDrawGrid)
        cbShowIndicators = findViewById(R.id.cbShowIndicators)
        btnSaveSettings = findViewById(R.id.btnSaveSettings)
        btnTestApiKey = findViewById(R.id.btnTestApiKey)
        tvApiKeyTestResult = findViewById(R.id.tvApiKeyTestResult)

        etPlaygroundInput = findViewById(R.id.etPlaygroundInput)
        btnPlaygroundSend = findViewById(R.id.btnPlaygroundSend)
        tvPlaygroundReply = findViewById(R.id.tvPlaygroundReply)
        tvLibrarySummary = findViewById(R.id.tvLibrarySummary)
    }

    private fun loadSettingsIntoForm() {
        val s = store.getSettings()
        when (s.provider) {
            AiProvider.GEMINI -> rbGemini.isChecked = true
            AiProvider.OPENAI_COMPATIBLE -> rbOpenAi.isChecked = true
            AiProvider.ON_DEVICE -> rbOnDevice.isChecked = true
        }
        etApiKey.setText(s.apiKey)
        etModel.setText(s.model)
        etBaseUrl.setText(s.baseUrl)
        etStepDelay.setText(s.stepDelayMs.toString())
        etMaxSteps.setText(s.maxSteps.toString())
        cbDrawGrid.isChecked = s.drawGridForAi
        cbShowIndicators.isChecked = s.showTapIndicators
        cbLocalUseGpu.isChecked = s.localUseGpu
        currentLocalModelPath = s.localModelPath

        // Auto-select any already-downloaded .litertlm model if none selected yet
        if (currentLocalModelPath.isBlank()) {
            val existing = ModelDownloader.listDownloadedModels(this).firstOrNull()
            if (existing != null) {
                currentLocalModelPath = existing.absolutePath
            }
        }
        updateProviderUiVisibility()
        refreshLocalModelStatus()
    }

    private fun updateProviderUiVisibility() {
        val isOnDevice = rbOnDevice.isChecked
        llRemoteSection.visibility = if (isOnDevice) View.GONE else View.VISIBLE
        llOnDeviceSection.visibility = if (isOnDevice) View.VISIBLE else View.GONE
        btnTestApiKey.text = if (isOnDevice) "Load & Test Local Model" else "Test API Key"
    }

    private fun refreshLocalModelStatus() {
        val f = if (currentLocalModelPath.isNotBlank()) File(currentLocalModelPath) else null
        if (f != null && f.exists()) {
            val mb = f.length() / (1024L * 1024L)
            val engineStatus = LocalModelEngine.currentStatus()
            tvLocalModelStatus.text = "Selected: ${f.name} (${mb} MB)\nEngine: $engineStatus"
        } else {
            val downloaded = ModelDownloader.listDownloadedModels(this)
            if (downloaded.isNotEmpty()) {
                currentLocalModelPath = downloaded.first().absolutePath
                val mb = downloaded.first().length() / (1024L * 1024L)
                tvLocalModelStatus.text = "Selected: ${downloaded.first().name} (${mb} MB)"
            } else {
                tvLocalModelStatus.text = "No local model yet. Tap 'Download Model' to get Gemma 4 E2B (Vision) or Qwen3 0.6B."
            }
        }
    }

    private fun readSettingsFromForm(): AgentSettings {
        val provider = when {
            rbOnDevice.isChecked -> AiProvider.ON_DEVICE
            rbOpenAi.isChecked -> AiProvider.OPENAI_COMPATIBLE
            else -> AiProvider.GEMINI
        }
        return AgentSettings(
            provider = provider,
            apiKey = etApiKey.text.toString().trim(),
            model = etModel.text.toString().trim().ifBlank {
                if (provider == AiProvider.GEMINI) VisionClient.DEFAULT_GEMINI_MODEL else "local-model"
            },
            baseUrl = etBaseUrl.text.toString().trim().ifBlank {
                if (provider == AiProvider.GEMINI) "https://generativelanguage.googleapis.com" else "http://127.0.0.1:8080/v1"
            },
            stepDelayMs = etStepDelay.text.toString().toLongOrNull() ?: 1400L,
            maxSteps = etMaxSteps.text.toString().toIntOrNull() ?: 35,
            drawGridForAi = cbDrawGrid.isChecked,
            showTapIndicators = cbShowIndicators.isChecked,
            localModelPath = currentLocalModelPath,
            localUseGpu = cbLocalUseGpu.isChecked
        )
    }

    private fun wireListeners() {
        btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnGrantAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(
                this,
                "Enable 'TapAgent AI Auto-Clicker' in Installed Services",
                Toast.LENGTH_LONG
            ).show()
        }

        btnMediaProjection.setOnClickListener {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
        }

        btnDownloadLocalModel.setOnClickListener {
            if (downloadJob?.isActive == true) {
                downloadCancelled = true
                downloadJob?.cancel()
                btnDownloadLocalModel.text = "Download Model"
                tvDownloadProgress.text = "Download cancelled."
                return@setOnClickListener
            }
            val labels = ModelDownloader.CATALOG.map { "${it.title} — ${it.approxSizeLabel}" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Download On-Device Model")
                .setItems(labels) { _, which ->
                    startModelDownload(ModelDownloader.CATALOG[which])
                }
                .show()
        }

        btnPickLocalFile.setOnClickListener {
            val downloaded = ModelDownloader.listDownloadedModels(this)
            if (downloaded.isNotEmpty()) {
                val options = downloaded.map { "${it.name} (${it.length() / (1024L * 1024L)} MB)" } +
                    listOf("Browse phone storage (.litertlm)...")
                AlertDialog.Builder(this)
                    .setTitle("Select Local Model")
                    .setItems(options.toTypedArray()) { _, which ->
                        if (which < downloaded.size) {
                            currentLocalModelPath = downloaded[which].absolutePath
                            store.saveSettings(readSettingsFromForm())
                            refreshLocalModelStatus()
                        } else {
                            pickLocalModelLauncher.launch(arrayOf("*/*"))
                        }
                    }
                    .show()
            } else {
                pickLocalModelLauncher.launch(arrayOf("*/*"))
            }
        }

        btnPickModel.setOnClickListener {
            val settings = readSettingsFromForm()
            if (settings.provider == AiProvider.OPENAI_COMPATIBLE) {
                val presets = arrayOf(
                    "Local llama.cpp / PocketPal (127.0.0.1:8080)",
                    "Ollama on LAN (192.168.1.100:11434)",
                    "LM Studio on LAN (192.168.1.100:1234)",
                    "OpenAI (gpt-4o-mini)"
                )
                AlertDialog.Builder(this)
                    .setTitle("Local / Compatible Server Presets")
                    .setItems(presets) { _, which ->
                        when (which) {
                            0 -> {
                                etBaseUrl.setText("http://127.0.0.1:8080/v1")
                                etModel.setText("local-model")
                            }
                            1 -> {
                                etBaseUrl.setText("http://192.168.1.100:11434/v1")
                                etModel.setText("qwen2.5vl")
                            }
                            2 -> {
                                etBaseUrl.setText("http://192.168.1.100:1234/v1")
                                etModel.setText("local-model")
                            }
                            3 -> {
                                etBaseUrl.setText("https://api.openai.com")
                                etModel.setText("gpt-4o-mini")
                            }
                        }
                        store.saveSettings(readSettingsFromForm())
                    }
                    .show()
                return@setOnClickListener
            }

            btnPickModel.isEnabled = false
            btnPickModel.text = "..."
            CoroutineScope(Dispatchers.IO).launch {
                val models = visionClient.listAvailableGeminiModels(settings)
                withContext(Dispatchers.Main) {
                    btnPickModel.isEnabled = true
                    btnPickModel.text = "Pick"
                    val items = models.toTypedArray()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Available Gemini Models")
                        .setItems(items) { _, which ->
                            etModel.setText(items[which])
                            store.saveSettings(readSettingsFromForm())
                            Toast.makeText(this@MainActivity, "Selected ${items[which]}", Toast.LENGTH_SHORT).show()
                        }
                        .show()
                }
            }
        }

        rgProvider.setOnCheckedChangeListener { _, checkedId ->
            updateProviderUiVisibility()
            if (checkedId == R.id.rbGemini) {
                if (!etBaseUrl.text.toString().contains("googleapis")) {
                    etBaseUrl.setText("https://generativelanguage.googleapis.com")
                }
                if (!etModel.text.toString().startsWith("gemini-")) {
                    etModel.setText(VisionClient.DEFAULT_GEMINI_MODEL)
                }
            } else if (checkedId == R.id.rbOpenAi) {
                if (etBaseUrl.text.toString().contains("googleapis") || etBaseUrl.text.isBlank()) {
                    etBaseUrl.setText("http://127.0.0.1:8080/v1")
                }
                if (etModel.text.toString().startsWith("gemini-") || etModel.text.isBlank()) {
                    etModel.setText("local-model")
                }
            } else if (checkedId == R.id.rbOnDevice) {
                refreshLocalModelStatus()
            }
        }

        btnSaveSettings.setOnClickListener {
            store.saveSettings(readSettingsFromForm())
            Toast.makeText(this, "AI settings saved", Toast.LENGTH_SHORT).show()
        }

        btnTestApiKey.setOnClickListener {
            val settings = readSettingsFromForm()
            store.saveSettings(settings)
            btnTestApiKey.isEnabled = false
            tvApiKeyTestResult.visibility = View.VISIBLE
            tvApiKeyTestResult.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))

            if (settings.provider == AiProvider.ON_DEVICE) {
                btnTestApiKey.text = "Loading..."
                tvApiKeyTestResult.text = "Initializing on-device model (may take 5–15s on first load)..."
                CoroutineScope(Dispatchers.IO).launch {
                    val (ok, msg) = LocalModelEngine.ensureLoaded(
                        context = this@MainActivity,
                        modelPath = settings.localModelPath,
                        useGpu = settings.localUseGpu
                    ) { status ->
                        runOnUiThread { tvApiKeyTestResult.text = status }
                    }
                    withContext(Dispatchers.Main) {
                        btnTestApiKey.isEnabled = true
                        btnTestApiKey.text = "Load & Test Local Model"
                        tvApiKeyTestResult.setTextColor(
                            ContextCompat.getColor(this@MainActivity, if (ok) R.color.status_ok else R.color.status_danger)
                        )
                        tvApiKeyTestResult.text = if (ok) "✓ $msg" else "✗ $msg"
                        refreshLocalModelStatus()
                    }
                }
            } else {
                btnTestApiKey.text = "Testing..."
                tvApiKeyTestResult.text = "Checking connection to ${settings.model}..."
                CoroutineScope(Dispatchers.IO).launch {
                    val (ok, msg) = visionClient.testConnection(settings)
                    withContext(Dispatchers.Main) {
                        btnTestApiKey.isEnabled = true
                        btnTestApiKey.text = "Test API Key"
                        tvApiKeyTestResult.setTextColor(
                            ContextCompat.getColor(this@MainActivity, if (ok) R.color.status_ok else R.color.status_danger)
                        )
                        tvApiKeyTestResult.text = if (ok) "✓ $msg" else "✗ $msg"
                    }
                }
            }
        }

        btnPlaygroundSend.setOnClickListener {
            val prompt = etPlaygroundInput.text?.toString()?.trim().orEmpty()
            if (prompt.isBlank()) {
                Toast.makeText(this, "Type a message first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val modelPath = currentLocalModelPath.ifBlank {
                ModelDownloader.listDownloadedModels(this).firstOrNull()?.absolutePath.orEmpty()
            }
            if (modelPath.isBlank()) {
                tvPlaygroundReply.text = "No local model downloaded yet. Switch to 'On-Device' above and tap 'Download Model' (Gemma 4 E2B or Qwen3 0.6B)."
                return@setOnClickListener
            }
            btnPlaygroundSend.isEnabled = false
            btnPlaygroundSend.text = "Thinking locally..."
            tvPlaygroundReply.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            tvPlaygroundReply.text = "Running on-device..."

            CoroutineScope(Dispatchers.IO).launch {
                val (ok, reply) = LocalModelEngine.chat(
                    context = this@MainActivity,
                    modelPath = modelPath,
                    useGpu = cbLocalUseGpu.isChecked,
                    userMessage = prompt
                ) { status ->
                    runOnUiThread { tvPlaygroundReply.text = status }
                }
                withContext(Dispatchers.Main) {
                    btnPlaygroundSend.isEnabled = true
                    btnPlaygroundSend.text = "Ask Local Model"
                    tvPlaygroundReply.setTextColor(
                        ContextCompat.getColor(this@MainActivity, if (ok) R.color.text_primary else R.color.status_danger)
                    )
                    tvPlaygroundReply.text = reply
                    refreshLocalModelStatus()
                }
            }
        }

        btnToggleOverlay.setOnClickListener {
            if (OverlayService.isRunning) {
                OverlayService.stop(this)
                btnToggleOverlay.postDelayed({ refreshStatus() }, 250L)
                return@setOnClickListener
            }
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Enable 'Display over other apps' first", Toast.LENGTH_SHORT).show()
                btnGrantOverlay.performClick()
                return@setOnClickListener
            }
            OverlayService.start(this)
            Toast.makeText(this, "Floating overlay launched — switch to any app or game!", Toast.LENGTH_SHORT).show()
            btnToggleOverlay.postDelayed({ refreshStatus() }, 250L)
        }
    }

    private fun startModelDownload(spec: com.tapagent.app.agent.LocalModelSpec) {
        downloadCancelled = false
        btnDownloadLocalModel.text = "Cancel Download"
        pbModelDownload.visibility = View.VISIBLE
        pbModelDownload.progress = 0
        tvDownloadProgress.visibility = View.VISIBLE
        tvDownloadProgress.text = "Starting download: ${spec.title}..."

        downloadJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                val file = ModelDownloader.download(
                    context = this@MainActivity,
                    spec = spec,
                    isCancelled = { downloadCancelled }
                ) { dlMb, totalMb, pct ->
                    runOnUiThread {
                        pbModelDownload.progress = pct
                        tvDownloadProgress.text = "Downloading ${spec.fileName}: $dlMb / $totalMb MB ($pct%)"
                    }
                }
                withContext(Dispatchers.Main) {
                    currentLocalModelPath = file.absolutePath
                    rbOnDevice.isChecked = true
                    updateProviderUiVisibility()
                    store.saveSettings(readSettingsFromForm())
                    btnDownloadLocalModel.text = "Download Model"
                    pbModelDownload.visibility = View.GONE
                    tvDownloadProgress.text = "✓ Downloaded ${file.name}! Tap 'Load & Test Local Model'."
                    refreshLocalModelStatus()
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    btnDownloadLocalModel.text = "Download Model"
                    pbModelDownload.visibility = View.GONE
                    tvDownloadProgress.text = "✗ ${t.message ?: "Download failed"}"
                }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                return cursor.getString(idx)
            }
        }
        return null
    }

    private fun refreshStatus() {
        val hasOverlay = Settings.canDrawOverlays(this)
        tvOverlayStatus.text = if (hasOverlay) "Enabled ✓" else "Required for floating UI"
        tvOverlayStatus.setTextColor(
            ContextCompat.getColor(this, if (hasOverlay) R.color.status_ok else R.color.status_warn)
        )

        val hasA11y = TapAgentAccessibilityService.isRunning()
        tvAccessibilityStatus.text = if (hasA11y) "Connected ✓" else "Required for tapping & vision"
        tvAccessibilityStatus.setTextColor(
            ContextCompat.getColor(this, if (hasA11y) R.color.status_ok else R.color.status_warn)
        )

        btnToggleOverlay.text = if (OverlayService.isRunning) {
            "Stop Floating Overlay"
        } else {
            "Launch Floating Overlay"
        }

        btnMediaProjection.text = if (ScreenCaptureManager.isActive) {
            "MediaProjection Screen Capture: Active ✓"
        } else {
            "Optional: Enable MediaProjection Screen Capture"
        }

        val targetCount = store.getTargets().size
        val workflowCount = store.getWorkflows().size
        tvLibrarySummary.text = "Taught library: $targetCount targets, $workflowCount workflows"
        refreshLocalModelStatus()
    }
}
