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
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tapagent.app.R
import com.tapagent.app.agent.VisionClient
import com.tapagent.app.data.AgentSettings
import com.tapagent.app.data.AiProvider
import com.tapagent.app.data.KnowledgeStore
import com.tapagent.app.service.OverlayService
import com.tapagent.app.service.ScreenCaptureManager
import com.tapagent.app.service.TapAgentAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    private lateinit var btnOpenLocalAiApp: Button
    private lateinit var etApiKey: EditText
    private lateinit var etModel: EditText
    private lateinit var btnPickModel: Button
    private lateinit var etBaseUrl: EditText
    private lateinit var etStepDelay: EditText
    private lateinit var etMaxSteps: EditText
    private lateinit var cbDrawGrid: CheckBox
    private lateinit var cbShowIndicators: CheckBox
    private lateinit var btnSaveSettings: Button
    private lateinit var btnTestApiKey: Button
    private lateinit var tvApiKeyTestResult: TextView
    private lateinit var tvLibrarySummary: TextView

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
        btnOpenLocalAiApp = findViewById(R.id.btnOpenLocalAiApp)
        etApiKey = findViewById(R.id.etApiKey)
        etModel = findViewById(R.id.etModel)
        btnPickModel = findViewById(R.id.btnPickModel)
        etBaseUrl = findViewById(R.id.etBaseUrl)
        etStepDelay = findViewById(R.id.etStepDelay)
        etMaxSteps = findViewById(R.id.etMaxSteps)
        cbDrawGrid = findViewById(R.id.cbDrawGrid)
        cbShowIndicators = findViewById(R.id.cbShowIndicators)
        btnSaveSettings = findViewById(R.id.btnSaveSettings)
        btnTestApiKey = findViewById(R.id.btnTestApiKey)
        tvApiKeyTestResult = findViewById(R.id.tvApiKeyTestResult)
        tvLibrarySummary = findViewById(R.id.tvLibrarySummary)
    }

    private fun loadSettingsIntoForm() {
        val s = store.getSettings()
        if (s.provider == AiProvider.GEMINI) {
            rbGemini.isChecked = true
        } else {
            rbOpenAi.isChecked = true
        }
        etApiKey.setText(s.apiKey)
        etModel.setText(s.model)
        etBaseUrl.setText(s.baseUrl)
        etStepDelay.setText(s.stepDelayMs.toString())
        etMaxSteps.setText(s.maxSteps.toString())
        cbDrawGrid.isChecked = s.drawGridForAi
        cbShowIndicators.isChecked = s.showTapIndicators
        btnOpenLocalAiApp.visibility = if (rbOpenAi.isChecked) View.VISIBLE else View.GONE
    }

    private fun readSettingsFromForm(): AgentSettings {
        val provider = if (rbGemini.isChecked) AiProvider.GEMINI else AiProvider.OPENAI_COMPATIBLE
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
            showTapIndicators = cbShowIndicators.isChecked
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

        btnOpenLocalAiApp.setOnClickListener {
            val launch = packageManager.getLaunchIntentForPackage("com.localai.app")
            if (launch != null) {
                startActivity(launch)
            } else {
                Toast.makeText(
                    this,
                    "Install LocalAI-debug.apk from GitHub first!",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        btnPickModel.setOnClickListener {
            val settings = readSettingsFromForm()
            if (settings.provider == AiProvider.OPENAI_COMPATIBLE) {
                val presets = arrayOf(
                    "LocalAI App on This Phone (127.0.0.1:8080)",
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
            btnOpenLocalAiApp.visibility = if (checkedId == R.id.rbOpenAi) View.VISIBLE else View.GONE
            if (checkedId == R.id.rbGemini) {
                if (!etBaseUrl.text.toString().contains("googleapis")) {
                    etBaseUrl.setText("https://generativelanguage.googleapis.com")
                }
                if (!etModel.text.toString().startsWith("gemini-")) {
                    etModel.setText(VisionClient.DEFAULT_GEMINI_MODEL)
                }
            } else {
                if (etBaseUrl.text.toString().contains("googleapis") || etBaseUrl.text.isBlank()) {
                    etBaseUrl.setText("http://127.0.0.1:8080/v1")
                }
                if (etModel.text.toString().startsWith("gemini-") || etModel.text.isBlank()) {
                    etModel.setText("local-model")
                }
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
            btnTestApiKey.text = "Testing..."
            tvApiKeyTestResult.visibility = View.VISIBLE
            tvApiKeyTestResult.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            tvApiKeyTestResult.text = "Checking connection to ${settings.baseUrl}..."

            CoroutineScope(Dispatchers.IO).launch {
                val (ok, msg) = visionClient.testConnection(settings)
                withContext(Dispatchers.Main) {
                    btnTestApiKey.isEnabled = true
                    btnTestApiKey.text = "Test API Key / LocalAI Connection"
                    tvApiKeyTestResult.setTextColor(
                        ContextCompat.getColor(this@MainActivity, if (ok) R.color.status_ok else R.color.status_danger)
                    )
                    tvApiKeyTestResult.text = if (ok) "✓ $msg" else "✗ $msg"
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
    }
}
