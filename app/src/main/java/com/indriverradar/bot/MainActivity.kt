package com.indriverradar.bot

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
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
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.launch

/**
 * Pantalla principal de configuración de BOT DRIVER para el flujo DRIVER TU TAXI BGA sin punteros.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvNotificationListenerStatus: TextView
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvAcceptedCount: TextView
    private lateinit var tvLastOffer: TextView
    private lateinit var switchBotEnabled: MaterialSwitch

    private lateinit var etRapidTargetPackage: TextInputEditText
    private lateinit var etRapidTriggerText: TextInputEditText
    private lateinit var etRapidLockoutCooldownMs: TextInputEditText

    private lateinit var btnSaveConfig: MaterialButton
    private lateinit var btnNotificationListenerSettings: MaterialButton
    private lateinit var btnAccessibilitySettings: MaterialButton
    private lateinit var btnOverlaySettings: MaterialButton
    private lateinit var btnToggleBubble: MaterialButton

    private lateinit var cardAccountSummary: MaterialCardView
    private lateinit var tvActiveTokenCode: TextView
    private lateinit var tvLicenseBannerStatus: TextView
    private lateinit var btnShowLicenseActivation: MaterialButton

    private lateinit var cardLicenseActivation: MaterialCardView
    private lateinit var tvLicenseGateMessage: TextView
    private lateinit var etLicenseCode: TextInputEditText
    private lateinit var btnActivateLicense: MaterialButton

    private lateinit var layoutBotWorkspace: LinearLayout

    private lateinit var licenseRepository: LicenseRepository
    private var manualLicenseSwitchOpen = false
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
        LicenseSessionGuard.ensureStarted(this)
        licenseRepository = LicenseRepository(this)

        bindViews()
        setupEdgeToEdgeInsets()
        loadFieldsFromConfig(BotConfig.getSettings(this))
        setupListeners()
        observeReactiveState()
        LicenseSessionGuard.revalidateAsync(this)
    }

    override fun onResume() {
        super.onResume()
        refreshSystemPermissionIndicators()
        LicenseSessionGuard.revalidateAsync(this)
    }

    private fun bindViews() {
        cardAccountSummary = findViewById(R.id.cardAccountSummary)
        tvActiveTokenCode = findViewById(R.id.tvActiveTokenCode)
        tvLicenseBannerStatus = findViewById(R.id.tvLicenseBannerStatus)
        btnShowLicenseActivation = findViewById(R.id.btnShowLicenseActivation)

        cardLicenseActivation = findViewById(R.id.cardLicenseActivation)
        tvLicenseGateMessage = findViewById(R.id.tvLicenseGateMessage)
        etLicenseCode = findViewById(R.id.etLicenseCode)
        btnActivateLicense = findViewById(R.id.btnActivateLicense)

        layoutBotWorkspace = findViewById(R.id.layoutBotWorkspace)

        tvNotificationListenerStatus = findViewById(R.id.tvNotificationListenerStatus)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvAcceptedCount = findViewById(R.id.tvAcceptedCount)
        tvLastOffer = findViewById(R.id.tvLastOffer)
        switchBotEnabled = findViewById(R.id.switchBotEnabled)

        etRapidTargetPackage = findViewById(R.id.etRapidTargetPackage)
        etRapidTriggerText = findViewById(R.id.etRapidTriggerText)
        etRapidLockoutCooldownMs = findViewById(R.id.etRapidLockoutCooldownMs)

        btnSaveConfig = findViewById(R.id.btnSaveConfig)
        btnNotificationListenerSettings = findViewById(R.id.btnNotificationListenerSettings)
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
        updatingSwitchProgrammatically = true
        switchBotEnabled.isChecked = settings.botEnabled
        updatingSwitchProgrammatically = false

        val rapid = settings.rapidConfigFor(BotConfig.PROFILE_RAPID_FIRE)
        etRapidTargetPackage.setText(rapid.targetPackage)
        etRapidTriggerText.setText(rapid.triggerText)
        etRapidLockoutCooldownMs.setText(rapid.lockoutCooldownMs.toString())
    }

    private fun setupListeners() {
        btnShowLicenseActivation.setOnClickListener {
            manualLicenseSwitchOpen = !manualLicenseSwitchOpen
            renderLicensingUi(LicenseSessionGuard.evaluationFlow.value)
        }

        btnActivateLicense.setOnClickListener {
            val rawCode = etLicenseCode.text?.toString().orEmpty()
            lifecycleScope.launch {
                btnActivateLicense.isEnabled = false
                val result = licenseRepository.activateToken(rawCode)
                btnActivateLicense.isEnabled = true
                result.onSuccess { record ->
                    manualLicenseSwitchOpen = false
                    etLicenseCode.setText("")
                    LicenseSessionGuard.revalidateAsync(this@MainActivity)
                    Toast.makeText(
                        this@MainActivity,
                        "Código activado: ${record.codigo} (${record.diasDuracion} día(s))",
                        Toast.LENGTH_LONG
                    ).show()
                }.onFailure { err ->
                    val errorMsg = err.localizedMessage ?: "No se pudo activar el código."
                    tvLicenseGateMessage.text = errorMsg
                    Toast.makeText(
                        this@MainActivity,
                        errorMsg,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        switchBotEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (!updatingSwitchProgrammatically) {
                if (!isChecked) {
                    BotConfig.setBotEnabled(this, false)
                    return@setOnCheckedChangeListener
                }
                if (!LicenseSessionGuard.isOperationAuthorized()) {
                    updatingSwitchProgrammatically = true
                    switchBotEnabled.isChecked = false
                    updatingSwitchProgrammatically = false
                    Toast.makeText(this, "Código de acceso activo requerido.", Toast.LENGTH_SHORT).show()
                    return@setOnCheckedChangeListener
                }
                lifecycleScope.launch {
                    val serverCheck = LicenseSessionGuard.revalidateNow(this@MainActivity)
                    if (serverCheck.authorized) {
                        BotConfig.setBotEnabled(this@MainActivity, true)
                    } else {
                        updatingSwitchProgrammatically = true
                        switchBotEnabled.isChecked = false
                        updatingSwitchProgrammatically = false
                        Toast.makeText(this@MainActivity, serverCheck.message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        btnSaveConfig.setOnClickListener {
            saveFormConfiguration()
        }

        btnNotificationListenerSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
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
                    LicenseSessionGuard.evaluationFlow.collect { eval ->
                        renderLicensingUi(eval)
                    }
                }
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
                    BotConfig.notificationListenerConnectedFlow.collect {
                        refreshSystemPermissionIndicators()
                    }
                }
                launch {
                    BotConfig.accessibilityConnectedFlow.collect {
                        refreshSystemPermissionIndicators()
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

    private fun renderLicensingUi(eval: LicenseEvaluationResult) {
        if (eval.authorized) {
            cardAccountSummary.visibility = View.VISIBLE
            val activeCode = eval.record?.codigo
                ?: licenseRepository.getSavedTokenCode()
                ?: "TOKEN"
            tvActiveTokenCode.text = "Código: $activeCode"
            tvLicenseBannerStatus.text = eval.message
            tvLicenseBannerStatus.setTextColor(ContextCompat.getColor(this, R.color.status_on_green))

            layoutBotWorkspace.visibility = View.VISIBLE
            cardLicenseActivation.visibility = if (manualLicenseSwitchOpen) View.VISIBLE else View.GONE
        } else {
            cardAccountSummary.visibility = View.GONE
            layoutBotWorkspace.visibility = View.GONE
            cardLicenseActivation.visibility = View.VISIBLE
            tvLicenseGateMessage.text = if (eval.state == EffectiveLicenseState.NO_LICENSE) {
                getString(R.string.license_gate_desc)
            } else {
                "${eval.message}\n\n${getString(R.string.license_gate_desc)}"
            }
        }
    }

    private fun saveFormConfiguration() {
        val current = BotConfig.getSettings(this)
        val targetPackage = etRapidTargetPackage.text?.toString()?.trim().orEmpty()
        val triggerText = etRapidTriggerText.text?.toString()?.trim().orEmpty()
            .ifEmpty { "SERVICIO DISPONIBLE,NUEVO SERVICIO,DRIVER TU TAXI BGA" }
        val lockoutCooldownMs = etRapidLockoutCooldownMs.text?.toString()?.trim()?.toLongOrNull()

        if (lockoutCooldownMs == null || lockoutCooldownMs < BotConfig.DEFAULT_RAPID_LOCKOUT_MS) {
            Toast.makeText(
                this,
                "La pausa tras rechazo o baneo debe ser >= ${BotConfig.DEFAULT_RAPID_LOCKOUT_MS} ms (30 s).",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val rapidCfg = current.rapidConfigFor(BotConfig.PROFILE_RAPID_FIRE).copy(
            targetPackage = targetPackage,
            triggerText = triggerText,
            triggerViewId = "",
            directCoordinateMode = false,
            lockoutCooldownMs = lockoutCooldownMs,
            enableOptionalFilters = false,
        )
        BotConfig.saveSettings(
            this,
            current.copy(
                activeProfile = BotProfile.RAPID_FIRE,
                activeProfileId = BotConfig.PROFILE_RAPID_FIRE,
                maxPickupKm = 0.0,
                minTripKm = 0.0,
                maxTripKm = 0.0,
                minFare = 0.0,
                maxFare = 0.0,
                minDelayMs = 0L,
                maxDelayMs = 0L,
                botEnabled = switchBotEnabled.isChecked,
            )
        )
        BotConfig.saveRapidProfileConfig(this, BotConfig.PROFILE_RAPID_FIRE, rapidCfg)
        notifySaveOutcome(switchBotEnabled.isChecked)
    }

    private fun notifySaveOutcome(botEnabled: Boolean) {
        if (botEnabled && !BotConfig.isNotificationListenerEnabled(this)) {
            Toast.makeText(
                this,
                "Configuración guardada. Activa la Escucha de Notificaciones para detectar alertas.",
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(this, "Configuración guardada correctamente.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchBubbleWithChecks() {
        lifecycleScope.launch {
            val serverCheck = LicenseSessionGuard.revalidateNow(this@MainActivity)
            if (!serverCheck.authorized) {
                Toast.makeText(
                    this@MainActivity,
                    serverCheck.message,
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            if (!Settings.canDrawOverlays(this@MainActivity)) {
                Toast.makeText(
                    this@MainActivity,
                    "Primero concede el permiso 'Mostrar sobre otras aplicaciones'.",
                    Toast.LENGTH_LONG
                ).show()
                openOverlayPermissionSettings(launchBubbleOnReturn = true)
                return@launch
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    return@launch
                }
            }
            startBubbleService()
        }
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
        val notifActive = BotConfig.syncNotificationListenerState(this)
        tvNotificationListenerStatus.text = getString(
            if (notifActive) R.string.status_active else R.string.status_inactive
        )
        tvNotificationListenerStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (notifActive) R.color.status_on_green else R.color.status_off_red
            )
        )

        val accessibilityActive = BotConfig.syncAccessibilityState(this)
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
}
