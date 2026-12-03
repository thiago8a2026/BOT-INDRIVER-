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
import com.google.android.material.button.MaterialButtonToggleGroup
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

    private lateinit var toggleProfileGroup: MaterialButtonToggleGroup
    private lateinit var cardInDriverParams: MaterialCardView
    private lateinit var cardRapidFireParams: MaterialCardView

    private lateinit var etMaxPickupKm: TextInputEditText
    private lateinit var etRatePer1Km: TextInputEditText
    private lateinit var etServiceFloorFare: TextInputEditText
    private lateinit var etIntermediateStopMultiplier: TextInputEditText
    private lateinit var switchRejectIntermediateStops: MaterialSwitch
    private lateinit var etMinDelayMs: TextInputEditText
    private lateinit var etMaxDelayMs: TextInputEditText
    private lateinit var etInDriverAcceptX: TextInputEditText
    private lateinit var etInDriverAcceptY: TextInputEditText
    private lateinit var etInDriverPencilX: TextInputEditText
    private lateinit var etInDriverPencilY: TextInputEditText
    private lateinit var switchCounterOfferEnabled: MaterialSwitch
    private lateinit var etCounterOfferMarginPercent: TextInputEditText
    private lateinit var btnPickInDriverPoint: MaterialButton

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
    private lateinit var btnSaveRapidConfig: MaterialButton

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
    private var updatingProfileProgrammatically = false
    private var updatingRateFieldProgrammatically = false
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

        toggleProfileGroup = findViewById(R.id.toggleProfileGroup)
        cardInDriverParams = findViewById(R.id.cardInDriverParams)
        cardRapidFireParams = findViewById(R.id.cardRapidFireParams)

        etMaxPickupKm = findViewById(R.id.etMaxPickupKm)
        etRatePer1Km = findViewById(R.id.etRatePer1Km)
        etServiceFloorFare = findViewById(R.id.etServiceFloorFare)
        etIntermediateStopMultiplier = findViewById(R.id.etIntermediateStopMultiplier)
        switchRejectIntermediateStops = findViewById(R.id.switchRejectIntermediateStops)
        etMinDelayMs = findViewById(R.id.etMinDelayMs)
        etMaxDelayMs = findViewById(R.id.etMaxDelayMs)
        etInDriverAcceptX = findViewById(R.id.etInDriverAcceptX)
        etInDriverAcceptY = findViewById(R.id.etInDriverAcceptY)
        etInDriverPencilX = findViewById(R.id.etInDriverPencilX)
        etInDriverPencilY = findViewById(R.id.etInDriverPencilY)
        switchCounterOfferEnabled = findViewById(R.id.switchCounterOfferEnabled)
        etCounterOfferMarginPercent = findViewById(R.id.etCounterOfferMarginPercent)
        btnPickInDriverPoint = findViewById(R.id.btnPickInDriverPoint)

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
        btnSaveRapidConfig = findViewById(R.id.btnSaveRapidConfig)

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
        updatingRateFieldProgrammatically = true
        etMaxPickupKm.setText(formatRate(settings.maxPickupKm))
        etRatePer1Km.setText(if (settings.ratePer1Km > 0.0) formatRate(settings.ratePer1Km) else "")
        updatingRateFieldProgrammatically = false
        etServiceFloorFare.setText(formatRate(settings.serviceFloorFare))
        etIntermediateStopMultiplier.setText(formatRate(settings.intermediateStopMultiplier))
        switchRejectIntermediateStops.isChecked = settings.rejectIntermediateStops
        etMinDelayMs.setText(settings.minDelayMs.toString())
        etMaxDelayMs.setText(settings.maxDelayMs.toString())
        etInDriverAcceptX.setText(settings.inDriverAcceptX.toString())
        etInDriverAcceptY.setText(settings.inDriverAcceptY.toString())
        etInDriverPencilX.setText(settings.inDriverPencilX.toString())
        etInDriverPencilY.setText(settings.inDriverPencilY.toString())
        switchCounterOfferEnabled.isChecked = settings.counterOfferEnabled
        etCounterOfferMarginPercent.setText(settings.counterOfferMaxMarginPercent.toString())

        etRapidTargetPackage.setText(settings.rapidTargetPackage)
        etRapidTriggerText.setText(settings.rapidTriggerText)
        etRapidTriggerViewId.setText(settings.rapidTriggerViewId)
        switchRapidDirectMode.isChecked = settings.rapidDirectCoordinateMode
        switchRapidOptionalFilters.isChecked = settings.rapidEnableOptionalFilters
        etRapidTapX.setText(settings.rapidTapX.toString())
        etRapidTapY.setText(settings.rapidTapY.toString())
        etRapidGestureDurationMs.setText(settings.rapidGestureDurationMs.toString())
        etRapidCooldownMs.setText(settings.rapidCooldownMs.toString())
        etRapidLockoutCooldownMs.setText(settings.rapidLockoutCooldownMs.toString())

        updatingSwitchProgrammatically = true
        switchBotEnabled.isChecked = settings.botEnabled
        updatingSwitchProgrammatically = false

        applyProfileUi(settings.activeProfile)
    }

    private fun applyProfileUi(profile: BotProfile) {
        updatingProfileProgrammatically = true
        val targetButtonId = if (profile == BotProfile.RAPID_FIRE) {
            R.id.btnProfileRapidFire
        } else {
            R.id.btnProfileInDriver
        }
        if (toggleProfileGroup.checkedButtonId != targetButtonId) {
            toggleProfileGroup.check(targetButtonId)
        }
        updatingProfileProgrammatically = false

        val isRapid = profile == BotProfile.RAPID_FIRE
        cardInDriverParams.visibility = if (isRapid) View.GONE else View.VISIBLE
        cardRapidFireParams.visibility = if (isRapid) View.VISIBLE else View.GONE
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

        toggleProfileGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingProfileProgrammatically) return@addOnButtonCheckedListener
            val selectedProfile = if (checkedId == R.id.btnProfileRapidFire) {
                BotProfile.RAPID_FIRE
            } else {
                BotProfile.INDRIVER
            }
            applyProfileUi(selectedProfile)
            BotConfig.setActiveProfile(this, selectedProfile)
        }

        etRatePer1Km.doAfterTextChanged { editable ->
            if (updatingRateFieldProgrammatically) return@doAfterTextChanged
            val parsedRate = OfferParser.parsePositiveRateInput(editable?.toString())
            BotConfig.updateLiveRatePer1Km(this@MainActivity, parsedRate)
        }

        etMaxPickupKm.doAfterTextChanged { editable ->
            if (updatingRateFieldProgrammatically) return@doAfterTextChanged
            val raw = editable?.toString()?.trim().orEmpty()
            if (raw.isEmpty()) return@doAfterTextChanged
            val parsedKm = OfferParser.parseLocalizedNumber(raw)
            if (parsedKm != null && parsedKm.isFinite() && parsedKm >= 0.0) {
                BotConfig.updateLiveMaxPickupKm(this@MainActivity, parsedKm)
            }
        }

        btnSaveConfig.setOnClickListener {
            saveFormConfiguration()
        }

        btnPickInDriverPoint.setOnClickListener {
            openOnScreenCoordinatePicker()
        }

        btnSaveRapidConfig.setOnClickListener {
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
                        val expectedProfileBtn = if (settings.activeProfile == BotProfile.RAPID_FIRE) {
                            R.id.btnProfileRapidFire
                        } else {
                            R.id.btnProfileInDriver
                        }
                        if (toggleProfileGroup.checkedButtonId != expectedProfileBtn) {
                            applyProfileUi(settings.activeProfile)
                        }
                        if (switchRapidDirectMode.isChecked != settings.rapidDirectCoordinateMode) {
                            switchRapidDirectMode.isChecked = settings.rapidDirectCoordinateMode
                        }
                        val xText = settings.rapidTapX.toString()
                        if (!etRapidTapX.hasFocus() && etRapidTapX.text?.toString() != xText) {
                            etRapidTapX.setText(xText)
                        }
                        val yText = settings.rapidTapY.toString()
                        if (!etRapidTapY.hasFocus() && etRapidTapY.text?.toString() != yText) {
                            etRapidTapY.setText(yText)
                        }
                        val rateText = if (settings.ratePer1Km > 0.0) formatRate(settings.ratePer1Km) else ""
                        if (!etRatePer1Km.hasFocus() && etRatePer1Km.text?.toString() != rateText) {
                            updatingRateFieldProgrammatically = true
                            etRatePer1Km.setText(rateText)
                            updatingRateFieldProgrammatically = false
                        }
                        val inDriverXText = settings.inDriverAcceptX.toString()
                        if (!etInDriverAcceptX.hasFocus() && etInDriverAcceptX.text?.toString() != inDriverXText) {
                            etInDriverAcceptX.setText(inDriverXText)
                        }
                        val inDriverYText = settings.inDriverAcceptY.toString()
                        if (!etInDriverAcceptY.hasFocus() && etInDriverAcceptY.text?.toString() != inDriverYText) {
                            etInDriverAcceptY.setText(inDriverYText)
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

    private fun saveFormConfiguration() {
        val current = BotConfig.getSettings(this)
        val activeProfile = if (toggleProfileGroup.checkedButtonId == R.id.btnProfileRapidFire) {
            BotProfile.RAPID_FIRE
        } else {
            BotProfile.INDRIVER
        }

        if (activeProfile == BotProfile.INDRIVER) {
            val maxPickupKm = OfferParser.parseLocalizedNumber(etMaxPickupKm.text?.toString()?.trim().orEmpty())
            val ratePer1Km = OfferParser.parsePositiveRateInput(etRatePer1Km.text?.toString())
            val rawFloor = etServiceFloorFare.text?.toString()?.trim().orEmpty()
            val serviceFloorFare = if (rawFloor.isEmpty()) 0.0 else OfferParser.parseLocalizedNumber(rawFloor)
            val rejectStops = switchRejectIntermediateStops.isChecked
            val stopMultiplier = etIntermediateStopMultiplier.text?.toString()?.trim()
                ?.ifEmpty { BotConfig.DEFAULT_INTERMEDIATE_STOP_MULTIPLIER.toString() }
                ?.replace(',', '.')?.toDoubleOrNull()
            val minDelay = etMinDelayMs.text?.toString()?.trim()?.toLongOrNull()
            val maxDelay = etMaxDelayMs.text?.toString()?.trim()?.toLongOrNull()
            val acceptX = etInDriverAcceptX.text?.toString()?.trim()?.ifEmpty { "0" }?.toIntOrNull()
            val acceptY = etInDriverAcceptY.text?.toString()?.trim()?.ifEmpty { "0" }?.toIntOrNull()
            val pencilX = etInDriverPencilX.text?.toString()?.trim()?.ifEmpty { "0" }?.toIntOrNull()
            val pencilY = etInDriverPencilY.text?.toString()?.trim()?.ifEmpty { "0" }?.toIntOrNull()
            val counterOfferEnabled = switchCounterOfferEnabled.isChecked
            val counterMargin = etCounterOfferMarginPercent.text?.toString()?.trim()
                ?.ifEmpty { BotConfig.DEFAULT_COUNTER_OFFER_MARGIN_PERCENT.toString() }?.toIntOrNull()

            if (maxPickupKm == null ||
                serviceFloorFare == null || stopMultiplier == null ||
                minDelay == null || maxDelay == null ||
                acceptX == null || acceptY == null ||
                pencilX == null || pencilY == null || counterMargin == null ||
                !maxPickupKm.isFinite() ||
                !serviceFloorFare.isFinite() || !stopMultiplier.isFinite()
            ) {
                Toast.makeText(this, "Completa todos los campos de inDriver con números válidos.", Toast.LENGTH_SHORT).show()
                return
            }

            if (maxPickupKm < 0.0 || serviceFloorFare < 0.0 ||
                stopMultiplier !in BotConfig.MIN_INTERMEDIATE_STOP_MULTIPLIER..BotConfig.MAX_INTERMEDIATE_STOP_MULTIPLIER ||
                minDelay < 0L || acceptX < 0 || acceptY < 0 || pencilX < 0 || pencilY < 0 ||
                counterMargin !in 0..BotConfig.MAX_COUNTER_OFFER_MARGIN_PERCENT
            ) {
                Toast.makeText(
                    this,
                    "Recogida (km) >= 0, piso >= 0, multiplicador ${BotConfig.MIN_INTERMEDIATE_STOP_MULTIPLIER}-${BotConfig.MAX_INTERMEDIATE_STOP_MULTIPLIER} y margen 0-${BotConfig.MAX_COUNTER_OFFER_MARGIN_PERCENT}%.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            if (minDelay > maxDelay) {
                Toast.makeText(
                    this,
                    "El retraso mínimo no puede ser mayor que el máximo.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            val updated = current.copy(
                activeProfile = BotProfile.INDRIVER,
                maxPickupKm = maxPickupKm,
                ratePer1Km = ratePer1Km,
                serviceFloorFare = serviceFloorFare,
                rejectIntermediateStops = rejectStops,
                intermediateStopMultiplier = stopMultiplier,
                minDelayMs = minDelay,
                maxDelayMs = maxDelay,
                inDriverAcceptX = acceptX,
                inDriverAcceptY = acceptY,
                inDriverPencilX = pencilX,
                inDriverPencilY = pencilY,
                counterOfferEnabled = counterOfferEnabled,
                counterOfferMaxMarginPercent = counterMargin,
                botEnabled = switchBotEnabled.isChecked,
            )
            BotConfig.saveSettings(this, updated)
            if (ratePer1Km <= 0.0) {
                Toast.makeText(
                    this,
                    "Sin tarifa por 1 km (> 0): SIN_TARIFA_KM activa (no enviará ofertas).",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                notifySaveOutcome(updated.botEnabled)
            }
            return
        }

        // Guardar únicamente el perfil Disparo Rápido sin alterar los parámetros de inDriver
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

        if (targetPackage.isEmpty()) {
            Toast.makeText(this, "Ingresa el package name de la app objetivo.", Toast.LENGTH_SHORT).show()
            return
        }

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

        val updated = current.copy(
            activeProfile = BotProfile.RAPID_FIRE,
            botEnabled = switchBotEnabled.isChecked,
            rapidTargetPackage = targetPackage,
            rapidTriggerText = triggerText,
            rapidTriggerViewId = triggerViewId,
            rapidDirectCoordinateMode = directMode,
            rapidTapX = tapX,
            rapidTapY = tapY,
            rapidGestureDurationMs = durationMs,
            rapidCooldownMs = cooldownMs,
            rapidLockoutCooldownMs = lockoutCooldownMs,
            rapidEnableOptionalFilters = enableOptionalFilters,
        )
        BotConfig.saveSettings(this, updated)
        notifySaveOutcome(updated.botEnabled)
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
