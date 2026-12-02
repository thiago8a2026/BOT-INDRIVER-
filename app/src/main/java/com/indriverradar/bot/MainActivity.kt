package com.indriverradar.bot

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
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

    private lateinit var etMaxPickupMeters: TextInputEditText
    private lateinit var etMinTripMeters: TextInputEditText
    private lateinit var etMaxTripMeters: TextInputEditText
    private lateinit var etMinRatePerKm: TextInputEditText
    private lateinit var etMaxRatePerKm: TextInputEditText
    private lateinit var etMinDelayMs: TextInputEditText
    private lateinit var etMaxDelayMs: TextInputEditText
    private lateinit var etInDriverAcceptX: TextInputEditText
    private lateinit var etInDriverAcceptY: TextInputEditText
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

    private lateinit var cardAuthGate: MaterialCardView
    private lateinit var btnGoogleSignIn: MaterialButton
    private lateinit var cardAccountSummary: MaterialCardView
    private lateinit var tvSignedInEmail: TextView
    private lateinit var tvLicenseBannerStatus: TextView
    private lateinit var btnSignOut: MaterialButton
    private lateinit var btnShowLicenseActivation: MaterialButton

    private lateinit var cardLicenseActivation: MaterialCardView
    private lateinit var tvLicenseGateMessage: TextView
    private lateinit var etLicenseCode: TextInputEditText
    private lateinit var btnActivateLicense: MaterialButton

    private lateinit var cardAdminPanel: MaterialCardView
    private lateinit var chipGroupAdminDuration: ChipGroup
    private lateinit var etAdminCodeNote: TextInputEditText
    private lateinit var btnAdminGenerateCode: MaterialButton
    private lateinit var layoutLastGeneratedCode: LinearLayout
    private lateinit var tvLastGeneratedCode: TextView
    private lateinit var btnAdminCopyLastCode: MaterialButton
    private lateinit var tvAdminEmptyCodes: TextView
    private lateinit var adminCodesContainer: LinearLayout
    private lateinit var layoutBotWorkspace: LinearLayout

    private lateinit var licenseRepository: LicenseRepository
    private var adminCodesObserverJob: Job? = null
    private var manualLicenseSwitchOpen = false
    private var lastGeneratedCodeText: String = ""

    private var updatingSwitchProgrammatically = false
    private var updatingProfileProgrammatically = false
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

        if (licenseRepository.currentUser() == null) {
            lifecycleScope.launch {
                licenseRepository.attemptAutoSignIn(this@MainActivity)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSystemPermissionIndicators()
    }

    private fun bindViews() {
        cardAuthGate = findViewById(R.id.cardAuthGate)
        btnGoogleSignIn = findViewById(R.id.btnGoogleSignIn)
        cardAccountSummary = findViewById(R.id.cardAccountSummary)
        tvSignedInEmail = findViewById(R.id.tvSignedInEmail)
        tvLicenseBannerStatus = findViewById(R.id.tvLicenseBannerStatus)
        btnSignOut = findViewById(R.id.btnSignOut)
        btnShowLicenseActivation = findViewById(R.id.btnShowLicenseActivation)

        cardLicenseActivation = findViewById(R.id.cardLicenseActivation)
        tvLicenseGateMessage = findViewById(R.id.tvLicenseGateMessage)
        etLicenseCode = findViewById(R.id.etLicenseCode)
        btnActivateLicense = findViewById(R.id.btnActivateLicense)

        cardAdminPanel = findViewById(R.id.cardAdminPanel)
        chipGroupAdminDuration = findViewById(R.id.chipGroupAdminDuration)
        etAdminCodeNote = findViewById(R.id.etAdminCodeNote)
        btnAdminGenerateCode = findViewById(R.id.btnAdminGenerateCode)
        layoutLastGeneratedCode = findViewById(R.id.layoutLastGeneratedCode)
        tvLastGeneratedCode = findViewById(R.id.tvLastGeneratedCode)
        btnAdminCopyLastCode = findViewById(R.id.btnAdminCopyLastCode)
        tvAdminEmptyCodes = findViewById(R.id.tvAdminEmptyCodes)
        adminCodesContainer = findViewById(R.id.adminCodesContainer)
        layoutBotWorkspace = findViewById(R.id.layoutBotWorkspace)

        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvAcceptedCount = findViewById(R.id.tvAcceptedCount)
        tvLastOffer = findViewById(R.id.tvLastOffer)
        switchBotEnabled = findViewById(R.id.switchBotEnabled)

        toggleProfileGroup = findViewById(R.id.toggleProfileGroup)
        cardInDriverParams = findViewById(R.id.cardInDriverParams)
        cardRapidFireParams = findViewById(R.id.cardRapidFireParams)

        etMaxPickupMeters = findViewById(R.id.etMaxPickupMeters)
        etMinTripMeters = findViewById(R.id.etMinTripMeters)
        etMaxTripMeters = findViewById(R.id.etMaxTripMeters)
        etMinRatePerKm = findViewById(R.id.etMinRatePerKm)
        etMaxRatePerKm = findViewById(R.id.etMaxRatePerKm)
        etMinDelayMs = findViewById(R.id.etMinDelayMs)
        etMaxDelayMs = findViewById(R.id.etMaxDelayMs)
        etInDriverAcceptX = findViewById(R.id.etInDriverAcceptX)
        etInDriverAcceptY = findViewById(R.id.etInDriverAcceptY)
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
        etMaxPickupMeters.setText(settings.maxPickupMeters.toString())
        etMinTripMeters.setText(settings.minTripMeters.toString())
        etMaxTripMeters.setText(settings.maxTripMeters.toString())
        etMinRatePerKm.setText(formatRate(settings.minRatePerKm))
        etMaxRatePerKm.setText(formatRate(settings.maxRatePerKm))
        etMinDelayMs.setText(settings.minDelayMs.toString())
        etMaxDelayMs.setText(settings.maxDelayMs.toString())
        etInDriverAcceptX.setText(settings.inDriverAcceptX.toString())
        etInDriverAcceptY.setText(settings.inDriverAcceptY.toString())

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
        btnGoogleSignIn.setOnClickListener {
            lifecycleScope.launch {
                btnGoogleSignIn.isEnabled = false
                val result = licenseRepository.signInWithGoogle(this@MainActivity)
                btnGoogleSignIn.isEnabled = true
                result.onFailure { err ->
                    Toast.makeText(
                        this@MainActivity,
                        "No se pudo iniciar sesión: ${err.localizedMessage ?: "error de Google"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        btnSignOut.setOnClickListener {
            lifecycleScope.launch {
                adminCodesObserverJob?.cancel()
                adminCodesObserverJob = null
                manualLicenseSwitchOpen = false
                BotConfig.setBotEnabled(this@MainActivity, false)
                stopService(Intent(this@MainActivity, FloatingBubbleService::class.java))
                licenseRepository.signOut(this@MainActivity)
                Toast.makeText(this@MainActivity, "Sesión cerrada.", Toast.LENGTH_SHORT).show()
            }
        }

        btnShowLicenseActivation.setOnClickListener {
            manualLicenseSwitchOpen = !manualLicenseSwitchOpen
            renderLicensingUi(LicenseSessionGuard.evaluationFlow.value)
        }

        btnActivateLicense.setOnClickListener {
            val rawCode = etLicenseCode.text?.toString().orEmpty()
            lifecycleScope.launch {
                btnActivateLicense.isEnabled = false
                val result = licenseRepository.activateLicenseCode(rawCode)
                btnActivateLicense.isEnabled = true
                result.onSuccess { record ->
                    manualLicenseSwitchOpen = false
                    etLicenseCode.setText("")
                    Toast.makeText(
                        this@MainActivity,
                        "Licencia activada: ${record.code} (${record.durationLabel})",
                        Toast.LENGTH_LONG
                    ).show()
                }.onFailure { err ->
                    Toast.makeText(
                        this@MainActivity,
                        err.localizedMessage ?: "No se pudo activar el código.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        btnAdminGenerateCode.setOnClickListener {
            val selectedDuration = selectedAdminDuration()
            val note = etAdminCodeNote.text?.toString().orEmpty()
            lifecycleScope.launch {
                btnAdminGenerateCode.isEnabled = false
                val result = licenseRepository.createLicenseCode(selectedDuration, note)
                btnAdminGenerateCode.isEnabled = true
                result.onSuccess { record ->
                    lastGeneratedCodeText = record.code
                    tvLastGeneratedCode.text = "${record.code} (${record.durationLabel})"
                    layoutLastGeneratedCode.visibility = View.VISIBLE
                    etAdminCodeNote.setText("")
                    copyTextToClipboard(record.code, "Código generado y copiado: ${record.code}")
                }.onFailure { err ->
                    Toast.makeText(
                        this@MainActivity,
                        err.localizedMessage ?: "No se pudo generar el código.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        btnAdminCopyLastCode.setOnClickListener {
            if (lastGeneratedCodeText.isNotBlank()) {
                copyTextToClipboard(lastGeneratedCodeText, "Código copiado: $lastGeneratedCodeText")
            }
        }

        switchBotEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (!updatingSwitchProgrammatically) {
                if (isChecked && !LicenseSessionGuard.isOperationAuthorized()) {
                    updatingSwitchProgrammatically = true
                    switchBotEnabled.isChecked = false
                    updatingSwitchProgrammatically = false
                    Toast.makeText(this, "Licencia activa requerida.", Toast.LENGTH_SHORT).show()
                    return@setOnCheckedChangeListener
                }
                BotConfig.setBotEnabled(this, isChecked)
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
                    licenseRepository.observeAuthUser().collect { user ->
                        val isAdmin = user != null &&
                            LicenseValidator.isAdminEmail(user.email, user.isEmailVerified)
                        if (user == null) {
                            cardAuthGate.visibility = View.VISIBLE
                            cardAccountSummary.visibility = View.GONE
                            cardAdminPanel.visibility = View.GONE
                            adminCodesObserverJob?.cancel()
                            adminCodesObserverJob = null
                            adminCodesContainer.removeAllViews()
                        } else {
                            cardAuthGate.visibility = View.GONE
                            cardAccountSummary.visibility = View.VISIBLE
                            tvSignedInEmail.text = user.email ?: user.displayName ?: "Cuenta Google"
                            if (isAdmin) {
                                cardAdminPanel.visibility = View.VISIBLE
                                startObservingAdminCodes()
                            } else {
                                cardAdminPanel.visibility = View.GONE
                                adminCodesObserverJob?.cancel()
                                adminCodesObserverJob = null
                                adminCodesContainer.removeAllViews()
                            }
                        }
                        renderLicensingUi(LicenseSessionGuard.evaluationFlow.value)
                    }
                }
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

    private fun startObservingAdminCodes() {
        if (adminCodesObserverJob?.isActive == true) return
        adminCodesObserverJob = lifecycleScope.launch {
            licenseRepository.observeAllLicensesForAdmin()
                .catch { err ->
                    Toast.makeText(
                        this@MainActivity,
                        "Error cargando códigos admin: ${err.localizedMessage ?: "sin permisos"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
                .collect { records ->
                    renderAdminCodesList(records)
                }
        }
    }

    private fun renderLicensingUi(eval: LicenseEvaluationResult) {
        val user = licenseRepository.currentUser()
        if (user == null || eval.state == EffectiveLicenseState.UNAUTHENTICATED) {
            cardAuthGate.visibility = View.VISIBLE
            cardAccountSummary.visibility = View.GONE
            cardLicenseActivation.visibility = View.GONE
            layoutBotWorkspace.visibility = View.GONE
            btnShowLicenseActivation.visibility = View.GONE
            return
        }

        cardAuthGate.visibility = View.GONE
        cardAccountSummary.visibility = View.VISIBLE
        tvLicenseBannerStatus.text = eval.message
        tvLicenseBannerStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (eval.authorized) R.color.status_on_green else R.color.status_off_red
            )
        )

        if (eval.authorized) {
            layoutBotWorkspace.visibility = View.VISIBLE
            btnShowLicenseActivation.visibility =
                if (eval.state == EffectiveLicenseState.ADMIN_BYPASS) View.GONE else View.VISIBLE
            cardLicenseActivation.visibility =
                if (manualLicenseSwitchOpen && eval.state != EffectiveLicenseState.ADMIN_BYPASS) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
        } else {
            layoutBotWorkspace.visibility = View.GONE
            btnShowLicenseActivation.visibility = View.GONE
            cardLicenseActivation.visibility = View.VISIBLE
            tvLicenseGateMessage.text = "${eval.message}\n\n${getString(R.string.license_gate_desc)}"
        }
    }

    private fun renderAdminCodesList(records: List<LicenseRecord>) {
        adminCodesContainer.removeAllViews()
        if (records.isEmpty()) {
            tvAdminEmptyCodes.visibility = View.VISIBLE
            return
        }
        tvAdminEmptyCodes.visibility = View.GONE

        val inflater = LayoutInflater.from(this)
        val now = System.currentTimeMillis()
        for (record in records) {
            val itemView = inflater.inflate(R.layout.item_admin_license_code, adminCodesContainer, false)
            val tvCode = itemView.findViewById<TextView>(R.id.tvItemCode)
            val tvBadge = itemView.findViewById<TextView>(R.id.tvItemStatusBadge)
            val tvMeta = itemView.findViewById<TextView>(R.id.tvItemMeta)
            val tvBinding = itemView.findViewById<TextView>(R.id.tvItemBinding)

            val btnCopy = itemView.findViewById<MaterialButton>(R.id.btnItemCopy)
            val btnActivate = itemView.findViewById<MaterialButton>(R.id.btnItemActivate)
            val btnPause = itemView.findViewById<MaterialButton>(R.id.btnItemPause)
            val btnExtend = itemView.findViewById<MaterialButton>(R.id.btnItemExtend)
            val btnRevoke = itemView.findViewById<MaterialButton>(R.id.btnItemRevoke)
            val btnUnbind = itemView.findViewById<MaterialButton>(R.id.btnItemUnbind)

            val displayStatus = LicenseValidator.deriveAdminDisplayStatus(record, now)
            tvCode.text = record.code
            tvBadge.text = displayStatus.uppercase()
            val badgeColor = when {
                displayStatus.startsWith("Activo") || displayStatus.startsWith("Usado") -> R.color.status_on_green
                displayStatus == "Pausado" -> R.color.status_warn_amber
                else -> R.color.status_off_red
            }
            tvBadge.setTextColor(ContextCompat.getColor(this, badgeColor))

            val expiryText = if (record.durationEnum() == LicenseDuration.FOREVER) {
                "Sin vencimiento"
            } else {
                record.expiresAtMillis()?.let { LicenseValidator.formatDateShort(it) } ?: "Inicia al activar"
            }
            tvMeta.text = "Vigencia: ${record.durationLabel} • Vence: $expiryText"

            val boundInfo = buildString {
                if (!record.boundEmail.isNullOrBlank()) {
                    append("Usuario: ${record.boundEmail}")
                } else {
                    append("Sin usuario asignado")
                }
                if (!record.note.isNullOrBlank()) {
                    append(" • Nota: ${record.note}")
                }
            }
            tvBinding.text = boundInfo

            btnUnbind.visibility = if (record.boundUserId.isNullOrBlank()) View.GONE else View.VISIBLE
            btnActivate.isEnabled = record.statusEnum() != LicenseStatus.ACTIVE
            btnPause.isEnabled = record.statusEnum() == LicenseStatus.ACTIVE
            btnRevoke.isEnabled = record.statusEnum() != LicenseStatus.REVOKED

            btnCopy.setOnClickListener {
                copyTextToClipboard(record.code, "Código copiado: ${record.code}")
            }
            btnActivate.setOnClickListener {
                runAdminMutation { licenseRepository.setLicenseStatus(record.code, LicenseStatus.ACTIVE) }
            }
            btnPause.setOnClickListener {
                runAdminMutation { licenseRepository.setLicenseStatus(record.code, LicenseStatus.PAUSED) }
            }
            btnExtend.setOnClickListener {
                showExtendDurationDialog(record)
            }
            btnRevoke.setOnClickListener {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Revocar código ${record.code}")
                    .setMessage("Bloqueará inmediatamente al usuario que lo tenga activo.")
                    .setPositiveButton("Revocar") { _, _ ->
                        runAdminMutation {
                            licenseRepository.setLicenseStatus(record.code, LicenseStatus.REVOKED)
                        }
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
            btnUnbind.setOnClickListener {
                runAdminMutation { licenseRepository.unbindLicenseDevice(record.code) }
            }

            adminCodesContainer.addView(itemView)
        }
    }

    private fun showExtendDurationDialog(record: LicenseRecord) {
        val durations = LicenseDuration.entries.toTypedArray()
        val labels = durations.map { it.labelEs }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Extender ${record.code}")
            .setItems(labels) { _, which ->
                val chosen = durations[which]
                runAdminMutation { licenseRepository.extendLicense(record, chosen) }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun runAdminMutation(block: suspend () -> Result<Unit>) {
        lifecycleScope.launch {
            val result = block()
            result.onFailure { err ->
                Toast.makeText(
                    this@MainActivity,
                    err.localizedMessage ?: "Error ejecutando acción administrativa.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun selectedAdminDuration(): LicenseDuration {
        return when (chipGroupAdminDuration.checkedChipId) {
            R.id.chipDuration1m -> LicenseDuration.ONE_MONTH
            R.id.chipDuration3m -> LicenseDuration.THREE_MONTHS
            R.id.chipDuration1y -> LicenseDuration.ONE_YEAR
            R.id.chipDurationForever -> LicenseDuration.FOREVER
            else -> LicenseDuration.SEVEN_DAYS
        }
    }

    private fun copyTextToClipboard(text: String, toastMessage: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("ANTHI License Code", text))
        Toast.makeText(this, toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun saveFormConfiguration() {
        val current = BotConfig.getSettings(this)
        val activeProfile = if (toggleProfileGroup.checkedButtonId == R.id.btnProfileRapidFire) {
            BotProfile.RAPID_FIRE
        } else {
            BotProfile.INDRIVER
        }

        if (activeProfile == BotProfile.INDRIVER) {
            val maxPickup = etMaxPickupMeters.text?.toString()?.trim()?.toIntOrNull()
            val minTrip = etMinTripMeters.text?.toString()?.trim()?.toIntOrNull()
            val maxTrip = etMaxTripMeters.text?.toString()?.trim()?.toIntOrNull()
            val minRate = etMinRatePerKm.text?.toString()?.trim()?.replace(',', '.')?.toDoubleOrNull()
            val maxRate = etMaxRatePerKm.text?.toString()?.trim()?.replace(',', '.')?.toDoubleOrNull()
            val minDelay = etMinDelayMs.text?.toString()?.trim()?.toLongOrNull()
            val maxDelay = etMaxDelayMs.text?.toString()?.trim()?.toLongOrNull()
            val acceptX = etInDriverAcceptX.text?.toString()?.trim()?.ifEmpty { "0" }?.toIntOrNull()
            val acceptY = etInDriverAcceptY.text?.toString()?.trim()?.ifEmpty { "0" }?.toIntOrNull()

            if (maxPickup == null || minTrip == null || maxTrip == null ||
                minRate == null || maxRate == null || minDelay == null || maxDelay == null ||
                acceptX == null || acceptY == null ||
                !minRate.isFinite() || !maxRate.isFinite()
            ) {
                Toast.makeText(this, "Completa todos los campos de inDriver con números válidos.", Toast.LENGTH_SHORT).show()
                return
            }

            if (maxPickup < 0 || minTrip <= 0 || minRate < 0.0 || maxRate < 0.0 || minDelay < 0L || acceptX < 0 || acceptY < 0) {
                Toast.makeText(
                    this,
                    "Los parámetros deben ser mayores o iguales a cero (trayecto mínimo > 0).",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            if (minTrip > maxTrip || (maxRate > 0.0 && minRate > maxRate) || minDelay > maxDelay) {
                Toast.makeText(
                    this,
                    "Los valores mínimos no pueden ser mayores que los máximos.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            val updated = current.copy(
                activeProfile = BotProfile.INDRIVER,
                maxPickupMeters = maxPickup,
                minTripMeters = minTrip,
                maxTripMeters = maxTrip,
                minRatePerKm = minRate,
                maxRatePerKm = maxRate,
                minDelayMs = minDelay,
                maxDelayMs = maxDelay,
                inDriverAcceptX = acceptX,
                inDriverAcceptY = acceptY,
                botEnabled = switchBotEnabled.isChecked,
            )
            BotConfig.saveSettings(this, updated)
            notifySaveOutcome(updated.botEnabled)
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
        if (!LicenseSessionGuard.isOperationAuthorized()) {
            Toast.makeText(
                this,
                "Activa una licencia válida para iniciar la burbuja.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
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
