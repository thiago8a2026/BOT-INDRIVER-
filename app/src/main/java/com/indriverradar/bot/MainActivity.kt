package com.indriverradar.bot

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.launch

/**
 * Pantalla principal de configuración de InDriverRadarBot.
 * Permite editar los parámetros en SharedPreferences, consultar el estado de permisos
 * y controlar la burbuja flotante ON/OFF.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvAcceptedCount: TextView
    private lateinit var tvLastOffer: TextView
    private lateinit var switchBotEnabled: MaterialSwitch

    private lateinit var etMaxPickupMeters: TextInputEditText
    private lateinit var etMinTripMeters: TextInputEditText
    private lateinit var etMaxTripMeters: TextInputEditText
    private lateinit var etMinRatePerKm: TextInputEditText
    private lateinit var etMaxRatePerKm: TextInputEditText
    private lateinit var etMinDelayMs: TextInputEditText
    private lateinit var etMaxDelayMs: TextInputEditText

    private lateinit var btnSaveConfig: MaterialButton
    private lateinit var btnAccessibilitySettings: MaterialButton
    private lateinit var btnOverlaySettings: MaterialButton
    private lateinit var btnToggleBubble: MaterialButton

    private var updatingSwitchProgrammatically = false

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshSystemPermissionIndicators()
        if (Settings.canDrawOverlays(this)) {
            launchBubbleWithChecks()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Se recomienda permitir notificaciones para mantener estable la burbuja.",
                Toast.LENGTH_LONG
            ).show()
        }
        startBubbleService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        BotConfig.init(this)
        bindViews()
        setupEdgeToEdgeInsets()
        loadFieldsFromConfig(BotConfig.getSettings(this))
        setupListeners()
        observeReactiveState()
    }

    override fun onResume() {
        super.onResume()
        refreshSystemPermissionIndicators()
    }

    private fun bindViews() {
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvAcceptedCount = findViewById(R.id.tvAcceptedCount)
        tvLastOffer = findViewById(R.id.tvLastOffer)
        switchBotEnabled = findViewById(R.id.switchBotEnabled)

        etMaxPickupMeters = findViewById(R.id.etMaxPickupMeters)
        etMinTripMeters = findViewById(R.id.etMinTripMeters)
        etMaxTripMeters = findViewById(R.id.etMaxTripMeters)
        etMinRatePerKm = findViewById(R.id.etMinRatePerKm)
        etMaxRatePerKm = findViewById(R.id.etMaxRatePerKm)
        etMinDelayMs = findViewById(R.id.etMinDelayMs)
        etMaxDelayMs = findViewById(R.id.etMaxDelayMs)

        btnSaveConfig = findViewById(R.id.btnSaveConfig)
        btnAccessibilitySettings = findViewById(R.id.btnAccessibilitySettings)
        btnOverlaySettings = findViewById(R.id.btnOverlaySettings)
        btnToggleBubble = findViewById(R.id.btnToggleBubble)
    }

    private fun setupEdgeToEdgeInsets() {
        val scrollView = findViewById<ScrollView>(R.id.rootScrollView)
        val basePadding = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { view, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(
                left = basePadding + sysBars.left,
                top = basePadding + sysBars.top,
                right = basePadding + sysBars.right,
                bottom = basePadding + sysBars.bottom
            )
            insets
        }
    }

    private fun loadFieldsFromConfig(settings: BotSettings) {
        etMaxPickupMeters.setText(settings.maxPickupMeters.toString())
        etMinTripMeters.setText(settings.minTripMeters.toString())
        etMaxTripMeters.setText(settings.maxTripMeters.toString())
        etMinRatePerKm.setText(formatRate(settings.minRatePerKm))
        etMaxRatePerKm.setText(formatRate(settings.maxRatePerKm))
        etMinDelayMs.setText(settings.minDelayMs.toString())
        etMaxDelayMs.setText(settings.maxDelayMs.toString())

        updatingSwitchProgrammatically = true
        switchBotEnabled.isChecked = settings.botEnabled
        updatingSwitchProgrammatically = false
    }

    private fun setupListeners() {
        switchBotEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (!updatingSwitchProgrammatically) {
                BotConfig.setBotEnabled(this, isChecked)
            }
        }

        btnSaveConfig.setOnClickListener {
            saveFormConfiguration()
        }

        btnAccessibilitySettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnOverlaySettings.setOnClickListener {
            openOverlayPermissionSettings(launchBubbleOnReturn = false)
        }

        btnToggleBubble.setOnClickListener {
            if (BotConfig.bubbleRunningFlow.value) {
                stopService(Intent(this, FloatingBubbleService::class.java))
                Toast.makeText(this, "Burbuja flotante detenida.", Toast.LENGTH_SHORT).show()
            } else {
                launchBubbleWithChecks()
            }
        }
    }

    private fun observeReactiveState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    BotConfig.settingsFlow.collect { settings ->
                        if (switchBotEnabled.isChecked != settings.botEnabled) {
                            updatingSwitchProgrammatically = true
                            switchBotEnabled.isChecked = settings.botEnabled
                            updatingSwitchProgrammatically = false
                        }
                    }
                }
                launch {
                    BotConfig.acceptedCountFlow.collect { count ->
                        tvAcceptedCount.text = count.toString()
                    }
                }
                launch {
                    BotConfig.lastOfferSummaryFlow.collect { summary ->
                        tvLastOffer.text = summary
                    }
                }
                launch {
                    BotConfig.bubbleRunningFlow.collect { running ->
                        btnToggleBubble.text = getString(
                            if (running) R.string.btn_stop_bubble else R.string.btn_start_bubble
                        )
                    }
                }
            }
        }
    }

    private fun saveFormConfiguration() {
        val maxPickup = etMaxPickupMeters.text?.toString()?.trim()?.toIntOrNull()
        val minTrip = etMinTripMeters.text?.toString()?.trim()?.toIntOrNull()
        val maxTrip = etMaxTripMeters.text?.toString()?.trim()?.toIntOrNull()
        val minRate = etMinRatePerKm.text?.toString()?.trim()?.replace(',', '.')?.toDoubleOrNull()
        val maxRate = etMaxRatePerKm.text?.toString()?.trim()?.replace(',', '.')?.toDoubleOrNull()
        val minDelay = etMinDelayMs.text?.toString()?.trim()?.toLongOrNull()
        val maxDelay = etMaxDelayMs.text?.toString()?.trim()?.toLongOrNull()

        if (maxPickup == null || minTrip == null || maxTrip == null ||
            minRate == null || maxRate == null || minDelay == null || maxDelay == null ||
            !minRate.isFinite() || !maxRate.isFinite()
        ) {
            Toast.makeText(this, "Completa todos los campos con números válidos.", Toast.LENGTH_SHORT).show()
            return
        }

        if (maxPickup < 0 || minTrip <= 0 || minRate < 0.0 || minDelay < 0L) {
            Toast.makeText(
                this,
                "Los parámetros deben ser mayores o iguales a cero (trayecto mínimo > 0).",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (minTrip > maxTrip || minRate > maxRate || minDelay > maxDelay) {
            Toast.makeText(
                this,
                "Los valores mínimos no pueden ser mayores que los máximos.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val updated = BotSettings(
            maxPickupMeters = maxPickup,
            minTripMeters = minTrip,
            maxTripMeters = maxTrip,
            minRatePerKm = minRate,
            maxRatePerKm = maxRate,
            minDelayMs = minDelay,
            maxDelayMs = maxDelay,
            botEnabled = switchBotEnabled.isChecked,
        )
        BotConfig.saveSettings(this, updated)
        if (updated.botEnabled && !isAccessibilityServiceEnabled()) {
            Toast.makeText(
                this,
                "Configuración guardada. Activa el Servicio de Accesibilidad para usar el bot.",
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(this, "Configuración guardada correctamente.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchBubbleWithChecks() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Primero concede el permiso 'Mostrar sobre otras aplicaciones'.",
                Toast.LENGTH_LONG
            ).show()
            openOverlayPermissionSettings(launchBubbleOnReturn = true)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startBubbleService()
    }

    private fun openOverlayPermissionSettings(launchBubbleOnReturn: Boolean) {
        val packageIntent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        val fallbackIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
        try {
            if (launchBubbleOnReturn) {
                overlayPermissionLauncher.launch(packageIntent)
            } else {
                startActivity(packageIntent)
            }
        } catch (_: Exception) {
            if (launchBubbleOnReturn) {
                overlayPermissionLauncher.launch(fallbackIntent)
            } else {
                startActivity(fallbackIntent)
            }
        }
    }

    private fun startBubbleService() {
        val intent = Intent(this, FloatingBubbleService::class.java)
        try {
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "Burbuja flotante iniciada.", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "No se pudo iniciar la burbuja: ${e.localizedMessage ?: "error del sistema"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun refreshSystemPermissionIndicators() {
        val accessibilityActive = isAccessibilityServiceEnabled()
        tvAccessibilityStatus.text = getString(
            if (accessibilityActive) R.string.status_active else R.string.status_inactive
        )
        tvAccessibilityStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (accessibilityActive) R.color.status_on_green else R.color.status_off_red
            )
        )

        val overlayGranted = Settings.canDrawOverlays(this)
        tvOverlayStatus.text = getString(
            if (overlayGranted) R.string.status_granted else R.string.status_pending
        )
        tvOverlayStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (overlayGranted) R.color.status_on_green else R.color.status_warn_amber
            )
        )
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val manager = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return false
        val enabledServices = manager.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )
        val fullName = "$packageName/${InDriverAccessibilityService::class.java.name}"
        val shortName = "$packageName/.InDriverAccessibilityService"
        return enabledServices.any {
            it.id == fullName ||
                it.id == shortName ||
                it.resolveInfo?.serviceInfo?.name == InDriverAccessibilityService::class.java.name
        }
    }

    private fun formatRate(rate: Double): String {
        return if (rate % 1.0 == 0.0) rate.toLong().toString() else rate.toString()
    }
}
