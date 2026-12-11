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
import android.view.View
import android.view.accessibility.AccessibilityManager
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
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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

    private lateinit var etMaxPickupKm: TextInputEditText
    private lateinit var etMinTripKm: TextInputEditText
    private lateinit var etMaxTripKm: TextInputEditText
    private lateinit var etMinFare: TextInputEditText
    private lateinit var etMaxFare: TextInputEditText
    private lateinit var etMinDelayMs: TextInputEditText
    private lateinit var etMaxDelayMs: TextInputEditText

    private lateinit var etRapidTargetPackage: TextInputEditText
    private lateinit var etRapidTriggerText: TextInputEditText
    private lateinit var etRapidTriggerViewId: TextInputEditText
    private lateinit var switchRapidDirectMode: MaterialSwitch
    private lateinit var switchRapidOptionalFilters: MaterialSwitch
    private lateinit var etRapidTapX: TextInputEditText
    private lateinit var etRapidTapY: TextInputEditText
    private lateinit var etRapidGestureDurationMs: TextInputEditText
    private lateinit var etRapidCooldownMs: TextInputEditText
    private lateinit var etRapidLockoutCooldownMs: TextInputEditText
    private lateinit var btnPickRapidPoint: MaterialButton
    private lateinit var btnTestRapidShot: MaterialButton

    private lateinit var btnSaveConfig: MaterialButton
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
    private var pendingOpenTargetPicker = false
    private var testShotJob: Job? = null

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshSystemPermissionIndicators()
        if (Settings.canDrawOverlays(this)) {
            if (pendingOpenTargetPicker) {
                pendingOpenTargetPicker = false
                openOnScreenCoordinatePicker()
            } else {
                launchBubbleWithChecks()
            }
        } else {
            pendingOpenTargetPicker = false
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

        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvAcceptedCount = findViewById(R.id.tvAcceptedCount)
        tvLastOffer = findViewById(R.id.tvLastOffer)
        switchBotEnabled = findViewById(R.id.switchBotEnabled)

        etMaxPickupKm = findViewById(R.id.etMaxPickupKm)
        etMinTripKm = findViewById(R.id.etMinTripKm)
        etMaxTripKm = findViewById(R.id.etMaxTripKm)
        etMinFare = findViewById(R.id.etMinFare)
        etMaxFare = findViewById(R.id.etMaxFare)
        etMinDelayMs = findViewById(R.id.etMinDelayMs)
        etMaxDelayMs = findViewById(R.id.etMaxDelayMs)

        etRapidTargetPackage = findViewById(R.id.etRapidTargetPackage)
        etRapidTriggerText = findViewById(R.id.etRapidTriggerText)
        etRapidTriggerViewId = findViewById(R.id.etRapidTriggerViewId)
        switchRapidDirectMode = findViewById(R.id.switchRapidDirectMode)
        switchRapidOptionalFilters = findViewById(R.id.switchRapidOptionalFilters)
        etRapidTapX = findViewById(R.id.etRapidTapX)
        etRapidTapY = findViewById(R.id.etRapidTapY)
        etRapidGestureDurationMs = findViewById(R.id.etRapidGestureDurationMs)
        etRapidCooldownMs = findViewById(R.id.etRapidCooldownMs)
        etRapidLockoutCooldownMs = findViewById(R.id.etRapidLockoutCooldownMs)
        btnPickRapidPoint = findViewById(R.id.btnPickRapidPoint)
        btnTestRapidShot = findViewById(R.id.btnTestRapidShot)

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
        updatingSwitchProgrammatically = true
        switchBotEnabled.isChecked = settings.botEnabled
        updatingSwitchProgrammatically = false

        etMaxPickupKm.setText(formatRate(settings.maxPickupKm))
        etMinTripKm.setText(formatRate(settings.minTripKm))
        etMaxTripKm.setText(formatRate(settings.maxTripKm))
        etMinFare.setText(formatRate(settings.minFare))
        etMaxFare.setText(formatRate(settings.maxFare))
        etMinDelayMs.setText(settings.minDelayMs.toString())
        etMaxDelayMs.setText(settings.maxDelayMs.toString())

        val rapid = settings.rapidConfigFor(BotConfig.PROFILE_RAPID_FIRE)
        etRapidTargetPackage.setText(rapid.targetPackage)
        etRapidTriggerText.setText(rapid.triggerText)
        etRapidTriggerViewId.setText(rapid.triggerViewId)
        switchRapidDirectMode.isChecked = rapid.directCoordinateMode
        switchRapidOptionalFilters.isChecked = rapid.enableOptionalFilters
        etRapidTapX.setText(rapid.tapX.toString())
        etRapidTapY.setText(rapid.tapY.toString())
        etRapidGestureDurationMs.setText(rapid.gestureDurationMs.toString())
        etRapidCooldownMs.setText(rapid.cooldownMs.toString())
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

        btnPickRapidPoint.setOnClickListener {
            openOnScreenCoordinatePicker()
        }

        btnTestRapidShot.setOnClickListener {
            startTestShotCountdown()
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
                        val activeRapid = settings.rapidConfigFor(BotConfig.PROFILE_RAPID_FIRE)
                        if (switchRapidDirectMode.isChecked != activeRapid.directCoordinateMode) {
                            switchRapidDirectMode.isChecked = activeRapid.directCoordinateMode
                        }
                        if (switchRapidOptionalFilters.isChecked != activeRapid.enableOptionalFilters) {
                            switchRapidOptionalFilters.isChecked = activeRapid.enableOptionalFilters
                        }
                        val xText = activeRapid.tapX.toString()
                        if (!etRapidTapX.hasFocus() && etRapidTapX.text?.toString() != xText) {
                            etRapidTapX.setText(xText)
                        }
                        val yText = activeRapid.tapY.toString()
                        if (!etRapidTapY.hasFocus() && etRapidTapY.text?.toString() != yText) {
                            etRapidTapY.setText(yText)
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

    private fun parseOptionalNonNegativeDouble(input: TextInputEditText): Double? {
        val raw = input.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return 0.0
        val parsed = OfferParser.parseLocalizedNumber(raw) ?: return null
        return if (parsed.isFinite() && parsed >= 0.0) parsed else null
    }

    private fun parseOptionalNonNegativeLong(input: TextInputEditText): Long? {
        val raw = input.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return 0L
        val parsed = raw.toLongOrNull() ?: return null
        return if (parsed >= 0L) parsed else null
    }

    private fun saveFormConfiguration() {
        val current = BotConfig.getSettings(this)
        val maxPickupKm = parseOptionalNonNegativeDouble(etMaxPickupKm)
        val minTripKm = parseOptionalNonNegativeDouble(etMinTripKm)
        val maxTripKm = parseOptionalNonNegativeDouble(etMaxTripKm)
        val minFare = parseOptionalNonNegativeDouble(etMinFare)
        val maxFare = parseOptionalNonNegativeDouble(etMaxFare)
        val minDelayMs = parseOptionalNonNegativeLong(etMinDelayMs)
        val maxDelayMs = parseOptionalNonNegativeLong(etMaxDelayMs)

        if (maxPickupKm == null || minTripKm == null || maxTripKm == null ||
            minFare == null || maxFare == null || minDelayMs == null || maxDelayMs == null
        ) {
            Toast.makeText(this, "Revisa los valores numéricos de filtros y retraso (>= 0).", Toast.LENGTH_SHORT).show()
            return
        }
        if (maxTripKm > 0.0 && minTripKm > maxTripKm) {
            Toast.makeText(this, "El trayecto mínimo no puede ser mayor que el máximo.", Toast.LENGTH_LONG).show()
            return
        }
        if (maxFare > 0.0 && minFare > maxFare) {
            Toast.makeText(this, "La tarifa mínima no puede ser mayor que la máxima.", Toast.LENGTH_LONG).show()
            return
        }
        if (minDelayMs > maxDelayMs) {
            Toast.makeText(this, "El retraso mínimo no puede ser mayor que el máximo.", Toast.LENGTH_LONG).show()
            return
        }

        val targetPackage = etRapidTargetPackage.text?.toString()?.trim().orEmpty()
        val triggerText = etRapidTriggerText.text?.toString()?.trim().orEmpty()
        val triggerViewId = etRapidTriggerViewId.text?.toString()?.trim().orEmpty()
        val directMode = switchRapidDirectMode.isChecked
        val enableOptionalFilters = switchRapidOptionalFilters.isChecked
        val tapX = etRapidTapX.text?.toString()?.trim()?.toIntOrNull()
        val tapY = etRapidTapY.text?.toString()?.trim()?.toIntOrNull()
        val durationMs = etRapidGestureDurationMs.text?.toString()?.trim()?.toLongOrNull()
        val cooldownMs = etRapidCooldownMs.text?.toString()?.trim()?.toLongOrNull()
        val lockoutCooldownMs = etRapidLockoutCooldownMs.text?.toString()?.trim()?.toLongOrNull()

        if (tapX == null || tapY == null || durationMs == null || cooldownMs == null ||
            lockoutCooldownMs == null || tapX <= 0 || tapY <= 0 ||
            durationMs !in BotConfig.MIN_RAPID_GESTURE_DURATION_MS..BotConfig.MAX_RAPID_GESTURE_DURATION_MS ||
            cooldownMs !in BotConfig.MIN_RAPID_COOLDOWN_MS..BotConfig.MAX_RAPID_COOLDOWN_MS ||
            lockoutCooldownMs < BotConfig.MIN_RAPID_LOCKOUT_MS
        ) {
            Toast.makeText(
                this,
                "Revisa X/Y (> 0), toque (${BotConfig.MIN_RAPID_GESTURE_DURATION_MS}-${BotConfig.MAX_RAPID_GESTURE_DURATION_MS} ms), anti-rebote (${BotConfig.MIN_RAPID_COOLDOWN_MS}-${BotConfig.MAX_RAPID_COOLDOWN_MS} ms) y bloqueo (>= ${BotConfig.MIN_RAPID_LOCKOUT_MS} ms).",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val rapidCfg = RapidProfileConfig(
            targetPackage = targetPackage,
            triggerText = triggerText,
            triggerViewId = triggerViewId,
            directCoordinateMode = directMode,
            tapX = tapX,
            tapY = tapY,
            gestureDurationMs = durationMs,
            cooldownMs = cooldownMs,
            lockoutCooldownMs = lockoutCooldownMs,
            enableOptionalFilters = enableOptionalFilters,
        )
        BotConfig.saveSettings(
            this,
            current.copy(
                activeProfile = BotProfile.RAPID_FIRE,
                activeProfileId = BotConfig.PROFILE_RAPID_FIRE,
                maxPickupKm = maxPickupKm,
                minTripKm = minTripKm,
                maxTripKm = maxTripKm,
                minFare = minFare,
                maxFare = maxFare,
                minDelayMs = minDelayMs,
                maxDelayMs = maxDelayMs,
                botEnabled = switchBotEnabled.isChecked,
            )
        )
        BotConfig.saveRapidProfileConfig(this, BotConfig.PROFILE_RAPID_FIRE, rapidCfg)
        notifySaveOutcome(switchBotEnabled.isChecked)
    }

    private fun notifySaveOutcome(botEnabled: Boolean) {
        if (botEnabled && !isAccessibilityServiceEnabled()) {
            Toast.makeText(
                this,
                "Configuración guardada. Activa el Servicio de Accesibilidad para usar el bot.",
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(this, "Configuración guardada correctamente.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startTestShotCountdown() {
        if (!isAccessibilityServiceEnabled() || !InDriverAccessibilityService.isConnected()) {
            Toast.makeText(
                this,
                "Activa primero el Servicio de Accesibilidad para calibrar el disparo.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val tapX = etRapidTapX.text?.toString()?.trim()?.toIntOrNull()
        val tapY = etRapidTapY.text?.toString()?.trim()?.toIntOrNull()
        val durationMs = etRapidGestureDurationMs.text?.toString()?.trim()?.toLongOrNull()
            ?.coerceIn(BotConfig.MIN_RAPID_GESTURE_DURATION_MS, BotConfig.MAX_RAPID_GESTURE_DURATION_MS)
            ?: BotConfig.DEFAULT_RAPID_GESTURE_DURATION_MS
        if (tapX == null || tapY == null || tapX <= 0 || tapY <= 0) {
            Toast.makeText(this, "Ingresa coordenadas X e Y válidas (> 0).", Toast.LENGTH_SHORT).show()
            return
        }

        testShotJob?.cancel()
        testShotJob = lifecycleScope.launch {
            btnTestRapidShot.isEnabled = false
            try {
                for (seconds in 3 downTo 1) {
                    btnTestRapidShot.text = "Disparando en ${seconds}s..."
                    delay(1000L)
                }
                val dispatched = InDriverAccessibilityService.triggerTestTap(tapX, tapY, durationMs) { ok ->
                    runOnUiThread {
                        val msg = if (ok) {
                            "Disparo de prueba ejecutado en ($tapX, $tapY) [${durationMs}ms]."
                        } else {
                            "El gesto de prueba fue cancelado por el sistema."
                        }
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
                if (!dispatched) {
                    Toast.makeText(
                        this@MainActivity,
                        "No se pudo despachar el gesto de prueba.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } finally {
                btnTestRapidShot.text = getString(R.string.btn_test_rapid_shot)
                btnTestRapidShot.isEnabled = true
            }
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

    private fun openOnScreenCoordinatePicker() {
        if (!Settings.canDrawOverlays(this)) {
            pendingOpenTargetPicker = true
            Toast.makeText(
                this,
                "Concede el permiso Overlay para abrir la mira sobre la app objetivo.",
                Toast.LENGTH_LONG
            ).show()
            openOverlayPermissionSettings(launchBubbleOnReturn = true)
            return
        }

        val intent = Intent(this, FloatingBubbleService::class.java).apply {
            action = FloatingBubbleService.ACTION_OPEN_TARGET_PICKER
        }
        try {
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(
                this,
                "Arrastra la mira sobre el botón Aceptar objetivo y pulsa 'Fijar (X, Y)'.",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "No se pudo abrir el selector de punto: ${e.localizedMessage ?: "error del sistema"}",
                Toast.LENGTH_LONG
            ).show()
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
