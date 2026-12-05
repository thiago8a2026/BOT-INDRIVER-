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
    private lateinit var cardMovilParams: MaterialCardView
    private lateinit var cardPemilParams: MaterialCardView
    private lateinit var cardRapidFireParams: MaterialCardView

    private lateinit var etMaxPickupKm: TextInputEditText
    private lateinit var etRatePer1Km: TextInputEditText
    private lateinit var etServiceFloorFare: TextInputEditText
    private lateinit var etIntermediateStopMultiplier: TextInputEditText
    private lateinit var switchRejectIntermediateStops: MaterialSwitch
    private lateinit var etMinDelayMs: TextInputEditText
    private lateinit var etMaxDelayMs: TextInputEditText
    private lateinit var switchCounterOfferEnabled: MaterialSwitch

    private lateinit var etMovilTargetPackage: TextInputEditText
    private lateinit var etMovilMaxPickupKm: TextInputEditText
    private lateinit var switchMovilCash: MaterialSwitch
    private lateinit var switchMovilCard: MaterialSwitch
    private lateinit var switchMovilNequi: MaterialSwitch
    private lateinit var switchMovilDaviplata: MaterialSwitch
    private lateinit var switchMovilPlataformaAzul: MaterialSwitch
    private lateinit var switchMovilRequireM39: MaterialSwitch
    private lateinit var toggleMovilTimeGroup: MaterialButtonToggleGroup
    private lateinit var btnSaveMovilConfig: MaterialButton

    private lateinit var etPemilTargetPackage: TextInputEditText
    private lateinit var etPemilTriggerText: TextInputEditText
    private lateinit var etPemilBurstCount: TextInputEditText
    private lateinit var etPemilBurstIntervalMs: TextInputEditText
    private lateinit var etPemilGestureDurationMs: TextInputEditText
    private lateinit var etPemilLockoutMs: TextInputEditText
    private lateinit var switchPemilStopOnScreenChange: MaterialSwitch
    private lateinit var btnSavePemilConfig: MaterialButton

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
    private var updatingMovilFieldsProgrammatically = false
    private var lastRenderedProfileId: String = ""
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
        cardMovilParams = findViewById(R.id.cardMovilParams)
        cardPemilParams = findViewById(R.id.cardPemilParams)
        cardRapidFireParams = findViewById(R.id.cardRapidFireParams)

        etMaxPickupKm = findViewById(R.id.etMaxPickupKm)
        etRatePer1Km = findViewById(R.id.etRatePer1Km)
        etServiceFloorFare = findViewById(R.id.etServiceFloorFare)
        etIntermediateStopMultiplier = findViewById(R.id.etIntermediateStopMultiplier)
        switchRejectIntermediateStops = findViewById(R.id.switchRejectIntermediateStops)
        etMinDelayMs = findViewById(R.id.etMinDelayMs)
        etMaxDelayMs = findViewById(R.id.etMaxDelayMs)
        switchCounterOfferEnabled = findViewById(R.id.switchCounterOfferEnabled)

        etMovilTargetPackage = findViewById(R.id.etMovilTargetPackage)
        etMovilMaxPickupKm = findViewById(R.id.etMovilMaxPickupKm)
        switchMovilCash = findViewById(R.id.switchMovilCash)
        switchMovilCard = findViewById(R.id.switchMovilCard)
        switchMovilNequi = findViewById(R.id.switchMovilNequi)
        switchMovilDaviplata = findViewById(R.id.switchMovilDaviplata)
        switchMovilPlataformaAzul = findViewById(R.id.switchMovilPlataformaAzul)
        switchMovilRequireM39 = findViewById(R.id.switchMovilRequireM39)
        toggleMovilTimeGroup = findViewById(R.id.toggleMovilTimeGroup)
        btnSaveMovilConfig = findViewById(R.id.btnSaveMovilConfig)

        etPemilTargetPackage = findViewById(R.id.etPemilTargetPackage)
        etPemilTriggerText = findViewById(R.id.etPemilTriggerText)
        etPemilBurstCount = findViewById(R.id.etPemilBurstCount)
        etPemilBurstIntervalMs = findViewById(R.id.etPemilBurstIntervalMs)
        etPemilGestureDurationMs = findViewById(R.id.etPemilGestureDurationMs)
        etPemilLockoutMs = findViewById(R.id.etPemilLockoutMs)
        switchPemilStopOnScreenChange = findViewById(R.id.switchPemilStopOnScreenChange)
        btnSavePemilConfig = findViewById(R.id.btnSavePemilConfig)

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
        loadProfileSpecificFields(settings)

        updatingSwitchProgrammatically = true
        switchBotEnabled.isChecked = settings.botEnabled
        updatingSwitchProgrammatically = false

        applyProfileUi(settings.activeProfileId)
    }

    private fun loadProfileSpecificFields(settings: BotSettings) {
        updatingRateFieldProgrammatically = true
        etMaxPickupKm.setText(formatRate(settings.maxPickupKm))
        etRatePer1Km.setText(if (settings.ratePer1Km > 0.0) formatRate(settings.ratePer1Km) else "")
        updatingRateFieldProgrammatically = false
        etServiceFloorFare.setText(formatRate(settings.serviceFloorFare))
        etIntermediateStopMultiplier.setText(formatRate(settings.intermediateStopMultiplier))
        switchRejectIntermediateStops.isChecked = settings.rejectIntermediateStops
        etMinDelayMs.setText(settings.minDelayMs.toString())
        etMaxDelayMs.setText(settings.maxDelayMs.toString())
        switchCounterOfferEnabled.isChecked = settings.counterOfferEnabled

        val movil = settings.movilConfig
        updatingMovilFieldsProgrammatically = true
        etMovilTargetPackage.setText(movil.targetPackage)
        etMovilMaxPickupKm.setText(formatRate(movil.maxPickupKm))
        switchMovilCash.isChecked = movil.allowCash
        switchMovilCard.isChecked = movil.allowCard
        switchMovilNequi.isChecked = movil.allowNequi
        switchMovilDaviplata.isChecked = movil.allowDaviplata
        switchMovilPlataformaAzul.isChecked = movil.allowPlataformaAzul
        switchMovilRequireM39.isChecked = movil.requireM39Porteria
        val timeBtnId = arrivalTimeButtonId(movil.arrivalMinutes)
        if (toggleMovilTimeGroup.checkedButtonId != timeBtnId) {
            toggleMovilTimeGroup.check(timeBtnId)
        }
        updatingMovilFieldsProgrammatically = false

        val pemil = settings.pemilConfig
        etPemilTargetPackage.setText(pemil.targetPackage)
        etPemilTriggerText.setText(pemil.triggerText)
        etPemilBurstCount.setText(pemil.burstTapCount.toString())
        etPemilBurstIntervalMs.setText(pemil.burstIntervalMs.toString())
        etPemilGestureDurationMs.setText(pemil.gestureDurationMs.toString())
        etPemilLockoutMs.setText(pemil.lockoutCooldownMs.toString())
        switchPemilStopOnScreenChange.isChecked = pemil.stopOnScreenChange

        val rapid = settings.rapidConfigFor(settings.activeProfileId)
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

    private fun profileIdForButtonId(buttonId: Int): String = when (buttonId) {
        R.id.btnProfileMovil -> BotConfig.PROFILE_MOVIL
        R.id.btnProfileTaxsur -> BotConfig.PROFILE_TAXSUR
        R.id.btnProfileSivo -> BotConfig.PROFILE_SIVO
        R.id.btnProfilePemil -> BotConfig.PROFILE_PEMIL
        R.id.btnProfileRapidFire -> BotConfig.PROFILE_RAPID_FIRE
        else -> BotConfig.PROFILE_INDRIVER
    }

    private fun buttonIdForProfileId(profileId: String): Int = when (profileId) {
        BotConfig.PROFILE_MOVIL -> R.id.btnProfileMovil
        BotConfig.PROFILE_TAXSUR -> R.id.btnProfileTaxsur
        BotConfig.PROFILE_SIVO -> R.id.btnProfileSivo
        BotConfig.PROFILE_PEMIL -> R.id.btnProfilePemil
        BotConfig.PROFILE_RAPID_FIRE -> R.id.btnProfileRapidFire
        BotConfig.PROFILE_INDRIVER -> R.id.btnProfileInDriver
        else -> R.id.btnProfileRapidFire
    }

    private fun arrivalTimeButtonId(minutes: Int): Int = when (minutes) {
        2 -> R.id.btnMovilTime2
        3 -> R.id.btnMovilTime3
        5 -> R.id.btnMovilTime5
        6 -> R.id.btnMovilTime6
        8 -> R.id.btnMovilTime8
        else -> R.id.btnMovilTime4
    }

    private fun selectedArrivalMinutes(): Int = when (toggleMovilTimeGroup.checkedButtonId) {
        R.id.btnMovilTime2 -> 2
        R.id.btnMovilTime3 -> 3
        R.id.btnMovilTime5 -> 5
        R.id.btnMovilTime6 -> 6
        R.id.btnMovilTime8 -> 8
        else -> 4
    }

    private fun syncMovilFieldsIfIdle(movil: MovilModuleConfig) {
        updatingMovilFieldsProgrammatically = true
        try {
            if (!etMovilTargetPackage.hasFocus() && etMovilTargetPackage.text?.toString() != movil.targetPackage) {
                etMovilTargetPackage.setText(movil.targetPackage)
            }
            val pickupText = formatRate(movil.maxPickupKm)
            if (!etMovilMaxPickupKm.hasFocus() && etMovilMaxPickupKm.text?.toString() != pickupText) {
                etMovilMaxPickupKm.setText(pickupText)
            }
            if (switchMovilCash.isChecked != movil.allowCash) switchMovilCash.isChecked = movil.allowCash
            if (switchMovilCard.isChecked != movil.allowCard) switchMovilCard.isChecked = movil.allowCard
            if (switchMovilNequi.isChecked != movil.allowNequi) switchMovilNequi.isChecked = movil.allowNequi
            if (switchMovilDaviplata.isChecked != movil.allowDaviplata) {
                switchMovilDaviplata.isChecked = movil.allowDaviplata
            }
            if (switchMovilPlataformaAzul.isChecked != movil.allowPlataformaAzul) {
                switchMovilPlataformaAzul.isChecked = movil.allowPlataformaAzul
            }
            if (switchMovilRequireM39.isChecked != movil.requireM39Porteria) {
                switchMovilRequireM39.isChecked = movil.requireM39Porteria
            }
            val timeBtnId = arrivalTimeButtonId(movil.arrivalMinutes)
            if (toggleMovilTimeGroup.checkedButtonId != timeBtnId) {
                toggleMovilTimeGroup.check(timeBtnId)
            }
        } finally {
            updatingMovilFieldsProgrammatically = false
        }
    }

    private fun applyProfileUi(profileId: String) {
        lastRenderedProfileId = profileId
        updatingProfileProgrammatically = true
        val targetButtonId = buttonIdForProfileId(profileId)
        if (toggleProfileGroup.checkedButtonId != targetButtonId) {
            toggleProfileGroup.check(targetButtonId)
        }
        updatingProfileProgrammatically = false

        cardInDriverParams.visibility = if (profileId == BotConfig.PROFILE_INDRIVER) View.VISIBLE else View.GONE
        cardMovilParams.visibility = if (profileId == BotConfig.PROFILE_MOVIL) View.VISIBLE else View.GONE
        cardPemilParams.visibility = if (profileId == BotConfig.PROFILE_PEMIL) View.VISIBLE else View.GONE
        cardRapidFireParams.visibility = if (
            profileId != BotConfig.PROFILE_INDRIVER &&
            profileId != BotConfig.PROFILE_MOVIL &&
            profileId != BotConfig.PROFILE_PEMIL
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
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
            val selectedProfileId = profileIdForButtonId(checkedId)
            BotConfig.setActiveProfileId(this, selectedProfileId, syncOverlay = true)
            val refreshed = BotConfig.getSettings(this)
            applyProfileUi(selectedProfileId)
            loadProfileSpecificFields(refreshed)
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

        etMovilTargetPackage.doAfterTextChanged { editable ->
            if (updatingMovilFieldsProgrammatically) return@doAfterTextChanged
            val pkg = editable?.toString()?.trim().orEmpty()
            BotConfig.updateLiveMovilConfig(this@MainActivity) { it.copy(targetPackage = pkg) }
        }

        etMovilMaxPickupKm.doAfterTextChanged { editable ->
            if (updatingMovilFieldsProgrammatically) return@doAfterTextChanged
            val raw = editable?.toString()?.trim().orEmpty()
            if (raw.isEmpty()) return@doAfterTextChanged
            val parsedKm = OfferParser.parseLocalizedNumber(raw)
            if (parsedKm != null && parsedKm.isFinite() && parsedKm >= 0.0) {
                BotConfig.updateLiveMovilConfig(this@MainActivity) { it.copy(maxPickupKm = parsedKm) }
            }
        }

        val syncMovilSwitches = {
            if (!updatingMovilFieldsProgrammatically) {
                BotConfig.updateLiveMovilConfig(this@MainActivity) {
                    it.copy(
                        allowCash = switchMovilCash.isChecked,
                        allowCard = switchMovilCard.isChecked,
                        allowNequi = switchMovilNequi.isChecked,
                        allowDaviplata = switchMovilDaviplata.isChecked,
                        allowPlataformaAzul = switchMovilPlataformaAzul.isChecked,
                        requireM39Porteria = switchMovilRequireM39.isChecked,
                    )
                }
            }
        }
        switchMovilCash.setOnCheckedChangeListener { _, _ -> syncMovilSwitches() }
        switchMovilCard.setOnCheckedChangeListener { _, _ -> syncMovilSwitches() }
        switchMovilNequi.setOnCheckedChangeListener { _, _ -> syncMovilSwitches() }
        switchMovilDaviplata.setOnCheckedChangeListener { _, _ -> syncMovilSwitches() }
        switchMovilPlataformaAzul.setOnCheckedChangeListener { _, _ -> syncMovilSwitches() }
        switchMovilRequireM39.setOnCheckedChangeListener { _, _ -> syncMovilSwitches() }

        toggleMovilTimeGroup.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked || updatingMovilFieldsProgrammatically) return@addOnButtonCheckedListener
            val minutes = selectedArrivalMinutes()
            BotConfig.updateLiveMovilConfig(this@MainActivity) { it.copy(arrivalMinutes = minutes) }
        }

        btnSaveMovilConfig.setOnClickListener {
            saveFormConfiguration()
        }

        btnSavePemilConfig.setOnClickListener {
            saveFormConfiguration()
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
                        if (lastRenderedProfileId != settings.activeProfileId ||
                            toggleProfileGroup.checkedButtonId != buttonIdForProfileId(settings.activeProfileId)
                        ) {
                            applyProfileUi(settings.activeProfileId)
                            loadProfileSpecificFields(settings)
                        } else if (settings.activeProfileId == BotConfig.PROFILE_MOVIL) {
                            syncMovilFieldsIfIdle(settings.movilConfig)
                        } else {
                            val activeRapid = settings.rapidConfigFor(settings.activeProfileId)
                            if (switchRapidDirectMode.isChecked != activeRapid.directCoordinateMode) {
                                switchRapidDirectMode.isChecked = activeRapid.directCoordinateMode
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
                        val rateText = if (settings.ratePer1Km > 0.0) formatRate(settings.ratePer1Km) else ""
                        if (!etRatePer1Km.hasFocus() && etRatePer1Km.text?.toString() != rateText) {
                            updatingRateFieldProgrammatically = true
                            etRatePer1Km.setText(rateText)
                            updatingRateFieldProgrammatically = false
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
        val buttonProfileId = profileIdForButtonId(toggleProfileGroup.checkedButtonId)
        val activeProfileId = if (current.activeProfileId.startsWith("custom_") &&
            buttonProfileId == BotConfig.PROFILE_RAPID_FIRE
        ) {
            current.activeProfileId
        } else {
            buttonProfileId
        }

        if (activeProfileId == BotConfig.PROFILE_INDRIVER) {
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
            val counterOfferEnabled = switchCounterOfferEnabled.isChecked

            if (maxPickupKm == null ||
                serviceFloorFare == null || stopMultiplier == null ||
                minDelay == null || maxDelay == null ||
                !maxPickupKm.isFinite() ||
                !serviceFloorFare.isFinite() || !stopMultiplier.isFinite()
            ) {
                Toast.makeText(this, "Completa todos los campos de inDriver con números válidos.", Toast.LENGTH_SHORT).show()
                return
            }

            if (maxPickupKm < 0.0 || serviceFloorFare < 0.0 ||
                stopMultiplier !in BotConfig.MIN_INTERMEDIATE_STOP_MULTIPLIER..BotConfig.MAX_INTERMEDIATE_STOP_MULTIPLIER ||
                minDelay < 0L
            ) {
                Toast.makeText(
                    this,
                    "Recogida (km) >= 0, piso >= 0 y multiplicador ${BotConfig.MIN_INTERMEDIATE_STOP_MULTIPLIER}-${BotConfig.MAX_INTERMEDIATE_STOP_MULTIPLIER}.",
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
                activeProfileId = BotConfig.PROFILE_INDRIVER,
                maxPickupKm = maxPickupKm,
                ratePer1Km = ratePer1Km,
                serviceFloorFare = serviceFloorFare,
                rejectIntermediateStops = rejectStops,
                intermediateStopMultiplier = stopMultiplier,
                minDelayMs = minDelay,
                maxDelayMs = maxDelay,
                counterOfferEnabled = counterOfferEnabled,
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

        if (activeProfileId == BotConfig.PROFILE_MOVIL) {
            val maxPickup = OfferParser.parseLocalizedNumber(etMovilMaxPickupKm.text?.toString()?.trim().orEmpty())
            if (maxPickup == null || !maxPickup.isFinite() || maxPickup < 0.0) {
                Toast.makeText(this, "Ingresa una recogida máxima válida (>= 0 km) para Móvil.", Toast.LENGTH_SHORT).show()
                return
            }
            val movilCfg = current.movilConfig.copy(
                targetPackage = etMovilTargetPackage.text?.toString()?.trim().orEmpty(),
                maxPickupKm = maxPickup,
                allowCash = switchMovilCash.isChecked,
                allowCard = switchMovilCard.isChecked,
                allowNequi = switchMovilNequi.isChecked,
                allowDaviplata = switchMovilDaviplata.isChecked,
                allowPlataformaAzul = switchMovilPlataformaAzul.isChecked,
                requireM39Porteria = switchMovilRequireM39.isChecked,
                arrivalMinutes = selectedArrivalMinutes(),
            )
            val updated = current.copy(
                activeProfile = BotProfile.RAPID_FIRE,
                activeProfileId = BotConfig.PROFILE_MOVIL,
                botEnabled = switchBotEnabled.isChecked,
                movilConfig = movilCfg,
            )
            BotConfig.saveSettings(this, updated)
            notifySaveOutcome(updated.botEnabled)
            return
        }

        if (activeProfileId == BotConfig.PROFILE_PEMIL) {
            val targetPackage = etPemilTargetPackage.text?.toString()?.trim().orEmpty()
            val triggerText = etPemilTriggerText.text?.toString()?.trim()
                ?.ifEmpty { PemilModuleConfig.DEFAULT_TRIGGER_TEXT }
                ?: PemilModuleConfig.DEFAULT_TRIGGER_TEXT
            val burstCount = etPemilBurstCount.text?.toString()?.trim()?.toIntOrNull()
            val burstInterval = etPemilBurstIntervalMs.text?.toString()?.trim()?.toLongOrNull()
            val gestureDur = etPemilGestureDurationMs.text?.toString()?.trim()?.toLongOrNull()
            val lockoutMs = etPemilLockoutMs.text?.toString()?.trim()?.toLongOrNull()
            if (burstCount == null || burstInterval == null || gestureDur == null || lockoutMs == null ||
                burstCount !in PemilModuleConfig.MIN_BURST_TAP_COUNT..PemilModuleConfig.MAX_BURST_TAP_COUNT ||
                burstInterval !in PemilModuleConfig.MIN_BURST_INTERVAL_MS..PemilModuleConfig.MAX_BURST_INTERVAL_MS ||
                gestureDur !in BotConfig.MIN_RAPID_GESTURE_DURATION_MS..BotConfig.MAX_RAPID_GESTURE_DURATION_MS ||
                lockoutMs < BotConfig.MIN_RAPID_LOCKOUT_MS
            ) {
                Toast.makeText(
                    this,
                    "Pemil: ráfaga ${PemilModuleConfig.MIN_BURST_TAP_COUNT}-${PemilModuleConfig.MAX_BURST_TAP_COUNT}, intervalo ${PemilModuleConfig.MIN_BURST_INTERVAL_MS}-${PemilModuleConfig.MAX_BURST_INTERVAL_MS} ms, toque ${BotConfig.MIN_RAPID_GESTURE_DURATION_MS}-${BotConfig.MAX_RAPID_GESTURE_DURATION_MS} ms y bloqueo >= ${BotConfig.MIN_RAPID_LOCKOUT_MS} ms.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            val pemilCfg = current.pemilConfig.copy(
                targetPackage = targetPackage,
                triggerText = triggerText,
                burstTapCount = burstCount,
                burstIntervalMs = burstInterval,
                gestureDurationMs = gestureDur,
                lockoutCooldownMs = lockoutMs,
                stopOnScreenChange = switchPemilStopOnScreenChange.isChecked,
            )
            val updated = current.copy(
                activeProfile = BotProfile.RAPID_FIRE,
                activeProfileId = BotConfig.PROFILE_PEMIL,
                botEnabled = switchBotEnabled.isChecked,
                pemilConfig = pemilCfg,
            )
            BotConfig.saveSettings(this, updated)
            notifySaveOutcome(updated.botEnabled)
            return
        }

        // Guardar únicamente el perfil rápido activo (Taxsur, Sivo, Disparo Rápido o personalizado) sin alterar los demás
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

        if (activeProfileId == BotConfig.PROFILE_RAPID_FIRE && targetPackage.isEmpty()) {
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
                activeProfileId = activeProfileId,
                botEnabled = switchBotEnabled.isChecked,
            )
        )
        BotConfig.saveRapidProfileConfig(this, activeProfileId, rapidCfg)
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
