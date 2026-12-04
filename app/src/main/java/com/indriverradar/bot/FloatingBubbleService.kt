package com.indriverradar.bot

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.EnumMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Servicio en primer plano que dibuja la burbuja flotante (Overlay) movible
 * con barra de perfiles/apps (inDriver, Móvil, Taxsur, Sivo, Pemil),
 * 3 punteros independientes por perfil (Horizontal, Vertical, Tap Rápido) y bloqueo de posición.
 */
class FloatingBubbleService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var bubbleView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var btnToggle: Button? = null
    private var btnSecondary: Button? = null
    private var btnSwipePointer: ImageButton? = null
    private var tvTitle: TextView? = null
    private var tvCounter: TextView? = null

    // Panel colapsable con listas desplegables (Perfiles y Punteros)
    private var scrollPointerDrawer: android.widget.ScrollView? = null
    private var btnSectionProfilesHeader: TextView? = null
    private var layoutSectionProfilesBody: LinearLayout? = null
    private var btnSectionPointersHeader: TextView? = null
    private var profilesSectionExpanded: Boolean = true
    private var pointersSectionExpanded: Boolean = true

    private var containerProfileTabs: LinearLayout? = null
    private var btnProfileAdd: TextView? = null
    private var btnProfileEdit: TextView? = null
    private var layoutProfileEditor: LinearLayout? = null
    private var etProfileName: EditText? = null
    private var btnProfileEditorSave: TextView? = null
    private var btnProfileEditorCancel: TextView? = null
    private var editorIsAddMode: Boolean = false

    private var layoutPointerControls: LinearLayout? = null
    private var btnPtrHorizToggle: TextView? = null
    private var btnPtrHorizDir: TextView? = null
    private var btnPtrVertToggle: TextView? = null
    private var btnPtrVertDir: TextView? = null
    private var btnPtrTapToggle: TextView? = null
    private var btnPtrLockToggle: TextView? = null

    private var pickerView: View? = null
    private var pickerParams: WindowManager.LayoutParams? = null

    private data class PointerWindowHolder(
        val kind: OverlayPointerKind,
        val view: View,
        val params: WindowManager.LayoutParams,
        val iconView: ImageView,
        val badgeView: TextView,
        val resizeView: TextView,
    )

    private val activePointers = EnumMap<OverlayPointerKind, PointerWindowHolder>(OverlayPointerKind::class.java)
    private var renderedPointerProfileId: String? = null

    @Volatile
    private var manualGestureInFlight: Boolean = false
    private var activeToast: Toast? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = WeakReference(this)
        BotConfig.init(this)
        OverlayPointerConfig.init(this)
        LicenseSessionGuard.ensureStarted(this)
        createNotificationChannel()
        val initialSettings = BotConfig.getSettings(this)
        startForegroundWithType(
            profile = initialSettings.activeProfile,
            botEnabled = initialSettings.botEnabled,
            acceptedCount = BotConfig.acceptedCountFlow.value
        )

        if (!LicenseSessionGuard.isOperationAuthorized()) {
            BotConfig.setBotEnabled(this, false)
            Toast.makeText(
                this,
                "Código inactivo, expirado o bloqueado. Activa un código válido.",
                Toast.LENGTH_LONG
            ).show()
            stopSelf()
            return
        }
        LicenseSessionGuard.revalidateAsync(this)

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Permiso de superposición requerido para mostrar la burbuja.",
                Toast.LENGTH_SHORT
            ).show()
            stopSelf()
            return
        }

        ensureBubbleOnMainThread()

        // Observa bloqueo inmediato de licencia en segundo plano
        serviceScope.launch {
            LicenseSessionGuard.isAuthorizedFlow.collect { authorized ->
                if (!authorized || !LicenseSessionGuard.isOperationAuthorized()) {
                    BotConfig.setBotEnabled(this@FloatingBubbleService, false)
                    Toast.makeText(
                        this@FloatingBubbleService,
                        "Licencia inactiva o revocada. Bot bloqueado.",
                        Toast.LENGTH_LONG
                    ).show()
                    stopSelf()
                }
            }
        }

        // Mantiene sincronizados burbuja, punteros por perfil y notificación
        serviceScope.launch {
            combine(
                BotConfig.settingsFlow,
                BotConfig.acceptedCountFlow,
                OverlayPointerConfig.bundleFlow
            ) { settings, acceptedCount, pointerBundle ->
                Triple(settings, acceptedCount, pointerBundle)
            }.collect { (settings, count, pointerBundle) ->
                updateBubbleUi(settings, count, pointerBundle)
                updateNotification(settings.activeProfile, settings.botEnabled, count)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!LicenseSessionGuard.isOperationAuthorized()) {
            BotConfig.setBotEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureBubbleOnMainThread()
        if (intent?.action == ACTION_OPEN_TARGET_PICKER) {
            ensureTargetPickerOnMainThread()
        }
        return START_STICKY
    }

    private fun ensureBubbleOnMainThread() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (bubbleView == null) {
                setupFloatingBubble()
            }
        } else {
            mainHandler.post {
                if (bubbleView == null && Settings.canDrawOverlays(this)) {
                    setupFloatingBubble()
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun setupFloatingBubble() {
        if (bubbleView != null) return

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val themedContext = ContextThemeWrapper(this, R.style.Theme_InDriverRadarBot)
        val view = LayoutInflater.from(themedContext).inflate(R.layout.layout_floating_bubble, null)

        btnToggle = view.findViewById(R.id.btnBubbleToggle)
        btnSecondary = view.findViewById(R.id.btnBubbleSecondary)
        btnSwipePointer = view.findViewById(R.id.btnBubbleSwipePointer)
        tvTitle = view.findViewById(R.id.tvBubbleTitle)
        tvCounter = view.findViewById(R.id.tvBubbleCounter)
        val btnPickPoint = view.findViewById<ImageButton>(R.id.btnBubblePickPoint)
        val btnClose = view.findViewById<ImageButton>(R.id.btnBubbleClose)

        scrollPointerDrawer = view.findViewById(R.id.scrollPointerDrawer)
        btnSectionProfilesHeader = view.findViewById(R.id.btnSectionProfilesHeader)
        layoutSectionProfilesBody = view.findViewById(R.id.layoutSectionProfilesBody)
        btnSectionPointersHeader = view.findViewById(R.id.btnSectionPointersHeader)

        containerProfileTabs = view.findViewById(R.id.containerProfileTabs)
        btnProfileAdd = view.findViewById(R.id.btnProfileAdd)
        btnProfileEdit = view.findViewById(R.id.btnProfileEdit)
        layoutProfileEditor = view.findViewById(R.id.layoutProfileEditor)
        etProfileName = view.findViewById(R.id.etProfileName)
        btnProfileEditorSave = view.findViewById(R.id.btnProfileEditorSave)
        btnProfileEditorCancel = view.findViewById(R.id.btnProfileEditorCancel)

        layoutPointerControls = view.findViewById(R.id.layoutPointerControls)
        btnPtrHorizToggle = view.findViewById(R.id.btnPtrHorizToggle)
        btnPtrHorizDir = view.findViewById(R.id.btnPtrHorizDir)
        btnPtrVertToggle = view.findViewById(R.id.btnPtrVertToggle)
        btnPtrVertDir = view.findViewById(R.id.btnPtrVertDir)
        btnPtrTapToggle = view.findViewById(R.id.btnPtrTapToggle)
        btnPtrLockToggle = view.findViewById(R.id.btnPtrLockToggle)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 28
            y = 180
        }
        layoutParams = params

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val dragTouchListener = object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f
            private var isDragging = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        isDragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - initialTouchX).toInt()
                        val dy = (event.rawY - initialTouchY).toInt()
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            isDragging = true
                        }
                        if (isDragging) {
                            params.x = initialX + dx
                            params.y = initialY + dy
                            clampBubbleInsideScreen(view, params)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (isDragging) {
                            clampBubbleInsideScreen(view, params)
                        } else {
                            when (v.id) {
                                R.id.btnBubbleToggle,
                                R.id.btnBubbleSecondary -> v.performClick()
                                else -> openMainApp()
                            }
                        }
                        return true
                    }
                }
                return false
            }
        }

        view.setOnTouchListener(dragTouchListener)
        btnToggle?.setOnTouchListener(dragTouchListener)
        btnSecondary?.setOnTouchListener(dragTouchListener)

        btnToggle?.setOnClickListener {
            val current = BotConfig.getSettings(this).botEnabled
            BotConfig.setBotEnabled(this, !current)
        }

        btnSecondary?.setOnClickListener {
            val current = BotConfig.getSettings(this)
            when (current.activeProfileId) {
                BotConfig.PROFILE_INDRIVER -> BotConfig.setActiveProfileId(this, BotConfig.PROFILE_MOVIL)
                BotConfig.PROFILE_MOVIL -> BotConfig.setActiveProfileId(this, BotConfig.PROFILE_PEMIL)
                BotConfig.PROFILE_PEMIL -> BotConfig.setActiveProfileId(this, BotConfig.PROFILE_INDRIVER)
                else -> {
                    val cfg = current.rapidConfigFor(current.activeProfileId)
                    BotConfig.saveRapidProfileConfig(
                        this,
                        current.activeProfileId,
                        cfg.copy(directCoordinateMode = !cfg.directCoordinateMode)
                    )
                }
            }
        }

        btnSwipePointer?.setOnClickListener {
            val expanded = OverlayPointerConfig.togglePanelExpanded(this)
            showShortToast(if (expanded) "Panel punteros visible" else "Panel punteros minimizado")
        }

        btnSectionProfilesHeader?.setOnClickListener {
            profilesSectionExpanded = !profilesSectionExpanded
            if (!profilesSectionExpanded && layoutProfileEditor?.visibility == View.VISIBLE) {
                closeProfileEditor()
            }
            renderPointerControls(OverlayPointerConfig.getBundle(this))
        }

        btnSectionPointersHeader?.setOnClickListener {
            pointersSectionExpanded = !pointersSectionExpanded
            renderPointerControls(OverlayPointerConfig.getBundle(this))
        }

        btnPickPoint.setOnClickListener {
            if (BotConfig.getSettings(this).activeProfileId == BotConfig.PROFILE_MOVIL) {
                showShortToast("Móvil opera solo por accesibilidad (sin punteros).")
                return@setOnClickListener
            }
            ensureTargetPickerOnMainThread()
        }

        btnClose.setOnClickListener {
            stopSelf()
        }

        btnProfileAdd?.setOnClickListener {
            if (!profilesSectionExpanded) {
                profilesSectionExpanded = true
                renderPointerControls(OverlayPointerConfig.getBundle(this))
            }
            openProfileEditor(addMode = true)
        }
        btnProfileEdit?.setOnClickListener {
            if (!profilesSectionExpanded) {
                profilesSectionExpanded = true
                renderPointerControls(OverlayPointerConfig.getBundle(this))
            }
            openProfileEditor(addMode = false)
        }
        btnProfileEditorCancel?.setOnClickListener { closeProfileEditor() }
        btnProfileEditorSave?.setOnClickListener { saveProfileEditor() }

        btnPtrHorizToggle?.setOnClickListener {
            OverlayPointerConfig.togglePointerEnabled(this, OverlayPointerKind.HORIZONTAL)
        }
        btnPtrHorizDir?.setOnClickListener {
            val nextDir = OverlayPointerConfig.toggleHorizontalDir(this)
            showShortToast("Horizontal: ${if (nextDir == HorizontalSwipeDir.RIGHT_TO_LEFT) "Der → Izq" else "Izq → Der"}")
        }
        btnPtrVertToggle?.setOnClickListener {
            OverlayPointerConfig.togglePointerEnabled(this, OverlayPointerKind.VERTICAL)
        }
        btnPtrVertDir?.setOnClickListener {
            val nextDir = OverlayPointerConfig.toggleVerticalDir(this)
            showShortToast("Vertical: ${if (nextDir == VerticalSwipeDir.BOTTOM_TO_TOP) "Abajo → Arriba" else "Arriba → Abajo"}")
        }
        btnPtrTapToggle?.setOnClickListener {
            OverlayPointerConfig.togglePointerEnabled(this, OverlayPointerKind.TAP)
        }
        btnPtrLockToggle?.setOnClickListener {
            val locked = OverlayPointerConfig.toggleLocked(this)
            showShortToast(if (locked) "Punteros BLOQUEADOS para operar" else "Modo MOVER: arrastra los punteros")
        }

        val currentSettings = BotConfig.getSettings(this)
        val pointerBundle = OverlayPointerConfig.getBundle(this)
        updateBubbleUi(currentSettings, BotConfig.acceptedCountFlow.value, pointerBundle)

        try {
            windowManager?.addView(view, params)
            bubbleView = view
            BotConfig.setBubbleRunning(true)
        } catch (e: Exception) {
            bubbleView = null
            BotConfig.setBubbleRunning(false)
            Toast.makeText(
                this,
                "No se pudo mostrar la burbuja flotante: ${e.localizedMessage ?: "permiso requerido"}",
                Toast.LENGTH_LONG
            ).show()
            stopSelf()
        }
    }

    private fun openProfileEditor(addMode: Boolean) {
        val view = bubbleView ?: return
        val params = layoutParams ?: return
        val editorLayout = layoutProfileEditor ?: return
        val input = etProfileName ?: return

        editorIsAddMode = addMode
        val activeName = OverlayPointerConfig.getBundle(this).activeProfile.name
        input.setText(if (addMode) "" else activeName)
        input.setSelection(input.text?.length ?: 0)
        editorLayout.visibility = View.VISIBLE

        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        runCatching { windowManager?.updateViewLayout(view, params) }

        input.post {
            input.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun saveProfileEditor() {
        val raw = etProfileName?.text?.toString().orEmpty()
        val result = if (editorIsAddMode) {
            OverlayPointerConfig.addCustomProfile(this, raw)
        } else {
            OverlayPointerConfig.renameActiveProfile(this, raw)
        }
        if (result == null) {
            showShortToast("Ingresa un nombre válido")
            return
        }
        closeProfileEditor()
        showShortToast(if (editorIsAddMode) "Perfil creado: ${result.name}" else "Perfil: ${result.name}")
    }

    private fun closeProfileEditor() {
        val view = bubbleView ?: return
        val params = layoutParams ?: return
        val editorLayout = layoutProfileEditor ?: return
        val input = etProfileName

        if (input != null) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(input.windowToken, 0)
        }
        editorLayout.visibility = View.GONE
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        runCatching { windowManager?.updateViewLayout(view, params) }
    }

    private fun renderProfileTabs(bundle: OverlayPointerBundle) {
        val container = containerProfileTabs ?: return
        container.removeAllViews()
        val density = resources.displayMetrics.density
        val padH = (8f * density).toInt()
        val padV = (4f * density).toInt()
        val marginEnd = (4f * density).toInt()

        for (profile in bundle.profiles) {
            val isSelected = profile.id == bundle.activeProfileId
            val tab = TextView(this).apply {
                text = profile.name
                textSize = 10f
                setPadding(padH, padV, padH, padV)
                setSingleLine(true)
                setTextColor(
                    ContextCompat.getColor(
                        this@FloatingBubbleService,
                        if (isSelected) R.color.radar_bg else R.color.text_secondary
                    )
                )
                setTypeface(typeface, if (isSelected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                background = GradientDrawable().apply {
                    cornerRadius = 10f * density
                    setColor(
                        ContextCompat.getColor(
                            this@FloatingBubbleService,
                            if (isSelected) R.color.radar_cyan else R.color.radar_surface_elevated
                        )
                    )
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 0, marginEnd, 0)
                }
                setOnClickListener {
                    OverlayPointerConfig.selectProfile(this@FloatingBubbleService, profile.id)
                    showShortToast("Perfil: ${profile.name}")
                }
            }
            container.addView(tab)
        }
    }

    private fun renderPointerControls(bundle: OverlayPointerBundle) {
        val drawer = scrollPointerDrawer
        val active = bundle.activeProfile

        if (drawer != null) {
            drawer.visibility = if (bundle.panelExpanded) View.VISIBLE else View.GONE
            if (bundle.panelExpanded) {
                val dm = resources.displayMetrics
                val maxDrawerHeight = (dm.heightPixels * 0.42f).toInt().coerceAtLeast((140f * dm.density).toInt())
                drawer.layoutParams?.let { lp ->
                    if (lp.height != LinearLayout.LayoutParams.WRAP_CONTENT) {
                        lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                    }
                }
                drawer.post {
                    val v = bubbleView ?: return@post
                    val p = layoutParams ?: return@post
                    if (drawer.height > maxDrawerHeight) {
                        drawer.layoutParams = drawer.layoutParams?.apply { height = maxDrawerHeight }
                    }
                    clampBubbleInsideScreen(v, p)
                }
            }
        }

        val profArrow = if (profilesSectionExpanded) "▾" else "▸"
        btnSectionProfilesHeader?.text = getString(
            R.string.overlay_section_profiles_fmt,
            active.name,
            profArrow
        )
        layoutSectionProfilesBody?.visibility = if (profilesSectionExpanded) View.VISIBLE else View.GONE

        val isMovil = active.id == BotConfig.PROFILE_MOVIL
        val activeCount = listOf(active.horizontal.enabled, active.vertical.enabled, active.tap.enabled).count { it }
        val lockText = getString(if (bundle.locked) R.string.pointer_mode_locked else R.string.pointer_mode_move)
        val ptrArrow = if (pointersSectionExpanded) "▾" else "▸"
        btnSectionPointersHeader?.visibility = if (isMovil) View.GONE else View.VISIBLE
        btnSectionPointersHeader?.text = getString(
            R.string.overlay_section_pointers_fmt,
            activeCount,
            lockText,
            ptrArrow
        )
        layoutPointerControls?.visibility = if (!isMovil && pointersSectionExpanded) View.VISIBLE else View.GONE

        styleChipToggle(btnPtrHorizToggle, active.horizontal.enabled, R.color.radar_cyan)
        btnPtrHorizDir?.text = active.horizontalDir.badge

        styleChipToggle(btnPtrVertToggle, active.vertical.enabled, R.color.status_warn_amber)
        btnPtrVertDir?.text = active.verticalDir.badge

        styleChipToggle(btnPtrTapToggle, active.tap.enabled, R.color.radar_lime)

        btnPtrLockToggle?.let { lockBtn ->
            val density = resources.displayMetrics.density
            if (bundle.locked) {
                lockBtn.text = getString(R.string.pointer_mode_locked)
                lockBtn.setTextColor(ContextCompat.getColor(this, android.R.color.white))
                lockBtn.background = GradientDrawable().apply {
                    cornerRadius = 8f * density
                    setColor(ContextCompat.getColor(this@FloatingBubbleService, R.color.status_on_green))
                }
            } else {
                lockBtn.text = getString(R.string.pointer_mode_move)
                lockBtn.setTextColor(ContextCompat.getColor(this, R.color.radar_bg))
                lockBtn.background = GradientDrawable().apply {
                    cornerRadius = 8f * density
                    setColor(ContextCompat.getColor(this@FloatingBubbleService, R.color.radar_cyan))
                }
            }
        }

        val view = bubbleView
        val params = layoutParams
        if (view != null && params != null) {
            view.post { clampBubbleInsideScreen(view, params) }
        }
    }

    private fun clampBubbleInsideScreen(view: View, params: WindowManager.LayoutParams) {
        val dm = resources.displayMetrics
        val marginPx = (6f * dm.density).toInt()
        val viewW = view.width.takeIf { it > 0 } ?: return
        val viewH = view.height.takeIf { it > 0 } ?: return
        val maxX = (dm.widthPixels - viewW - marginPx).coerceAtLeast(marginPx)
        val maxY = (dm.heightPixels - viewH - marginPx).coerceAtLeast(marginPx)
        params.x = params.x.coerceIn(marginPx, maxX)
        params.y = params.y.coerceIn(marginPx, maxY)
        runCatching { windowManager?.updateViewLayout(view, params) }
    }

    private fun styleChipToggle(chip: TextView?, active: Boolean, activeColorRes: Int) {
        if (chip == null) return
        val density = resources.displayMetrics.density
        chip.background = GradientDrawable().apply {
            cornerRadius = 8f * density
            setColor(
                ContextCompat.getColor(
                    this@FloatingBubbleService,
                    if (active) activeColorRes else R.color.radar_surface_elevated
                )
            )
        }
        chip.setTextColor(
            ContextCompat.getColor(
                this,
                if (active) R.color.radar_bg else R.color.text_secondary
            )
        )
    }

    private fun syncOverlayPointers(bundle: OverlayPointerBundle) {
        if (!Settings.canDrawOverlays(this)) {
            removeAllOverlayPointers()
            return
        }
        val active = bundle.activeProfile
        val profileChanged = renderedPointerProfileId != active.id
        renderedPointerProfileId = active.id

        if (active.id == BotConfig.PROFILE_MOVIL) {
            removeAllOverlayPointers()
            return
        }

        for (kind in OverlayPointerKind.entries) {
            val state = active.pointerFor(kind)
            if (state.enabled) {
                ensureOrUpdatePointerWindow(
                    kind = kind,
                    state = state,
                    profile = active,
                    locked = bundle.locked,
                    forceMoveToSaved = profileChanged
                )
            } else {
                removeOverlayPointer(kind)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun ensureOrUpdatePointerWindow(
        kind: OverlayPointerKind,
        state: OverlayPointerState,
        profile: OverlayProfilePointers,
        locked: Boolean,
        forceMoveToSaved: Boolean,
    ) {
        val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager).also {
            windowManager = it
        }
        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(720)
        val screenHeight = dm.heightPixels.coerceAtLeast(1280)
        val density = dm.density
        val minSizePx = (48f * density).toInt().coerceAtLeast(48)
        val maxFrameW = (screenWidth * 0.92f).toInt().coerceAtLeast(minSizePx)
        val maxFrameH = (screenHeight * 0.65f).toInt().coerceAtLeast(minSizePx)

        val bounds = OverlayPointerConfig.resolveProfilePointerBounds(
            profile = profile,
            kind = kind,
            density = density,
            screenWidth = screenWidth,
            screenHeight = screenHeight
        )

        val existing = activePointers[kind]
        if (existing != null) {
            updatePointerVisuals(existing, profile, locked)
            if (forceMoveToSaved || existing.params.width != bounds.width || existing.params.height != bounds.height) {
                existing.params.x = bounds.left
                existing.params.y = bounds.top
                existing.params.width = bounds.width
                existing.params.height = bounds.height
                runCatching { wm.updateViewLayout(existing.view, existing.params) }
            }
            return
        }

        val themedContext = ContextThemeWrapper(this, R.style.Theme_InDriverRadarBot)
        val view = LayoutInflater.from(themedContext).inflate(R.layout.layout_overlay_pointer, null)
        val iconView = view.findViewById<ImageView>(R.id.ivOverlayPointerIcon)
        val badgeView = view.findViewById<TextView>(R.id.tvOverlayPointerBadge)
        val resizeView = view.findViewById<TextView>(R.id.vOverlayPointerResize)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            bounds.width,
            bounds.height,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bounds.left
            y = bounds.top
        }

        val holder = PointerWindowHolder(kind, view, params, iconView, badgeView, resizeView)
        updatePointerVisuals(holder, profile, locked)

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        view.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f
            private var isDragging = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                val bundle = OverlayPointerConfig.getBundle(this@FloatingBubbleService)
                val isLockedNow = bundle.locked
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        isDragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (isLockedNow) return true
                        val dx = (event.rawX - initialTouchX).toInt()
                        val dy = (event.rawY - initialTouchY).toInt()
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            isDragging = true
                        }
                        if (isDragging) {
                            val w = params.width.coerceAtLeast(minSizePx)
                            val h = params.height.coerceAtLeast(minSizePx)
                            params.x = (initialX + dx).coerceIn(0, (screenWidth - w).coerceAtLeast(0))
                            params.y = (initialY + dy).coerceIn(0, (screenHeight - h).coerceAtLeast(0))
                            runCatching { wm.updateViewLayout(view, params) }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        val loc = IntArray(2)
                        view.getLocationOnScreen(loc)
                        val w = (if (view.width > 0) view.width else params.width).coerceAtLeast(minSizePx)
                        val h = (if (view.height > 0) view.height else params.height).coerceAtLeast(minSizePx)
                        val left = loc[0].coerceAtLeast(0)
                        val top = loc[1].coerceAtLeast(0)
                        val frameRect = Rect(left, top, left + w, top + h)

                        if (isDragging && !isLockedNow) {
                            OverlayPointerConfig.savePointerBounds(this@FloatingBubbleService, kind, left, top, w, h)
                            showShortToast("${bundle.activeProfile.name} ${kindBadgeTitle(kind)} (${left},${top} • ${w}x${h})")
                        } else {
                            if (!isLockedNow) {
                                OverlayPointerConfig.savePointerBounds(this@FloatingBubbleService, kind, left, top, w, h)
                            }
                            executePointerGestureInRect(
                                kind = kind,
                                frameRect = frameRect,
                                touchX = event.rawX,
                                touchY = event.rawY,
                                profile = bundle.activeProfile
                            )
                        }
                        return true
                    }
                }
                return false
            }
        })

        resizeView.setOnTouchListener(object : View.OnTouchListener {
            private var startW = 0
            private var startH = 0
            private var startRawX = 0f
            private var startRawY = 0f

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                val bundle = OverlayPointerConfig.getBundle(this@FloatingBubbleService)
                if (bundle.locked) return false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startW = params.width.coerceAtLeast(minSizePx)
                        startH = params.height.coerceAtLeast(minSizePx)
                        startRawX = event.rawX
                        startRawY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - startRawX).toInt()
                        val dy = (event.rawY - startRawY).toInt()
                        val availW = (screenWidth - params.x).coerceAtLeast(minSizePx).coerceAtMost(maxFrameW)
                        val availH = (screenHeight - params.y).coerceAtLeast(minSizePx).coerceAtMost(maxFrameH)
                        params.width = (startW + dx).coerceIn(minSizePx, availW)
                        params.height = (startH + dy).coerceIn(minSizePx, availH)
                        runCatching { wm.updateViewLayout(view, params) }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        val loc = IntArray(2)
                        view.getLocationOnScreen(loc)
                        val left = loc[0].coerceAtLeast(0)
                        val top = loc[1].coerceAtLeast(0)
                        val w = params.width.coerceAtLeast(minSizePx)
                        val h = params.height.coerceAtLeast(minSizePx)
                        OverlayPointerConfig.savePointerBounds(this@FloatingBubbleService, kind, left, top, w, h)
                        showShortToast("${bundle.activeProfile.name} ${kindBadgeTitle(kind)} ${w}x${h}")
                        return true
                    }
                }
                return false
            }
        })

        try {
            wm.addView(view, params)
            activePointers[kind] = holder
        } catch (e: Exception) {
            showShortToast("Error puntero ${kind.name}: ${e.localizedMessage ?: "permiso"}")
        }
    }

    private fun updatePointerVisuals(
        holder: PointerWindowHolder,
        profile: OverlayProfilePointers,
        locked: Boolean,
    ) {
        val density = resources.displayMetrics.density
        val strokeColorRes = when (holder.kind) {
            OverlayPointerKind.HORIZONTAL -> R.color.radar_cyan
            OverlayPointerKind.VERTICAL -> R.color.status_warn_amber
            OverlayPointerKind.TAP -> R.color.radar_lime
        }
        val iconRes = when (holder.kind) {
            OverlayPointerKind.HORIZONTAL -> R.drawable.ic_swipe_horizontal
            OverlayPointerKind.VERTICAL -> R.drawable.ic_swipe_vertical
            OverlayPointerKind.TAP -> R.drawable.ic_pointer_tap
        }
        val badgeText = when (holder.kind) {
            OverlayPointerKind.HORIZONTAL -> "X${profile.horizontalDir.badge}"
            OverlayPointerKind.VERTICAL -> "Y${profile.verticalDir.badge}"
            OverlayPointerKind.TAP -> "RECT"
        }
        val strokeColor = ContextCompat.getColor(this, strokeColorRes)
        holder.iconView.setImageResource(iconRes)
        holder.iconView.imageTintList = ColorStateList.valueOf(strokeColor)
        holder.badgeView.text = if (locked) "$badgeText•" else badgeText
        holder.badgeView.setTextColor(strokeColor)
        holder.resizeView.visibility = if (locked) View.GONE else View.VISIBLE
        holder.resizeView.setTextColor(strokeColor)
        holder.view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 8f * density
            setColor(if (locked) 0x1A0A0E14 else 0x2E121821)
            setStroke(((if (locked) 2.2f else 1.8f) * density).toInt(), strokeColor)
        }
    }

    private fun kindBadgeTitle(kind: OverlayPointerKind): String = when (kind) {
        OverlayPointerKind.HORIZONTAL -> "X↔"
        OverlayPointerKind.VERTICAL -> "Y↕"
        OverlayPointerKind.TAP -> "RECT"
    }

    private fun executePointerGestureInRect(
        kind: OverlayPointerKind,
        frameRect: Rect,
        touchX: Float,
        touchY: Float,
        profile: OverlayProfilePointers,
    ) {
        if (manualGestureInFlight) return
        val wm = windowManager ?: return

        manualGestureInFlight = true
        for (holder in activePointers.values) {
            holder.params.flags = holder.params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            holder.view.alpha = 0.42f
            runCatching { wm.updateViewLayout(holder.view, holder.params) }
        }

        val bounds = OverlayPointerBounds(frameRect.left, frameRect.top, frameRect.right, frameRect.bottom)
        val (clampedX, clampedY) = bounds.clampPoint(touchX, touchY)

        val failsafeDelayMs = if (kind == OverlayPointerKind.TAP) 240L else 450L
        mainHandler.postDelayed({
            val dispatched = when (kind) {
                OverlayPointerKind.HORIZONTAL -> {
                    InDriverAccessibilityService.triggerManualHorizontalSwipe(
                        yPx = clampedY,
                        leftToRight = (profile.horizontalDir == HorizontalSwipeDir.LEFT_TO_RIGHT)
                    ) { restoreAllPointersTouchability() }
                }
                OverlayPointerKind.VERTICAL -> {
                    InDriverAccessibilityService.triggerManualVerticalSwipe(
                        xPx = clampedX,
                        yPx = clampedY,
                        topToBottom = (profile.verticalDir == VerticalSwipeDir.TOP_TO_BOTTOM)
                    ) { restoreAllPointersTouchability() }
                }
                OverlayPointerKind.TAP -> {
                    InDriverAccessibilityService.triggerManualTapInRect(
                        rect = frameRect,
                        preferX = clampedX,
                        preferY = clampedY,
                        profileLabel = profile.name
                    ) { restoreAllPointersTouchability() }
                }
            }

            if (!dispatched) {
                restoreAllPointersTouchability()
                showShortToast("Activa Accesibilidad de ANTHI para operar los punteros.")
            } else {
                mainHandler.postDelayed({ restoreAllPointersTouchability() }, failsafeDelayMs)
            }
        }, 30L)
    }

    private fun applyAutomationPassThrough(passThrough: Boolean) {
        if (manualGestureInFlight) return
        val updateAction = {
            val wm = windowManager
            if (wm != null) {
                for (holder in activePointers.values) {
                    holder.params.flags = if (passThrough) {
                        holder.params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    } else {
                        holder.params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    }
                    holder.view.alpha = if (passThrough) 0.35f else 1.0f
                    runCatching { wm.updateViewLayout(holder.view, holder.params) }
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateAction()
        } else {
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    updateAction()
                } finally {
                    latch.countDown()
                }
            }
            runCatching { latch.await(80L, TimeUnit.MILLISECONDS) }
        }
    }

    private fun restoreAllPointersTouchability() {
        manualGestureInFlight = false
        val wm = windowManager ?: return
        for (holder in activePointers.values) {
            holder.params.flags = holder.params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            holder.view.alpha = 1.0f
            runCatching { wm.updateViewLayout(holder.view, holder.params) }
        }
    }

    private fun removeOverlayPointer(kind: OverlayPointerKind) {
        val holder = activePointers.remove(kind) ?: return
        runCatching { windowManager?.removeView(holder.view) }
    }

    private fun removeAllOverlayPointers() {
        manualGestureInFlight = false
        val wm = windowManager
        for (holder in activePointers.values) {
            runCatching { wm?.removeView(holder.view) }
        }
        activePointers.clear()
    }

    private fun showShortToast(msg: String) {
        activeToast?.cancel()
        activeToast = Toast.makeText(this, msg, Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun ensureTargetPickerOnMainThread() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            setupTargetPicker()
        } else {
            mainHandler.post {
                if (Settings.canDrawOverlays(this)) {
                    setupTargetPicker()
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun setupTargetPicker() {
        if (pickerView != null) return

        val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager).also {
            windowManager = it
        }
        val themedContext = ContextThemeWrapper(this, R.style.Theme_InDriverRadarBot)
        val view = LayoutInflater.from(themedContext).inflate(R.layout.layout_target_picker, null)

        val ivCrosshair = view.findViewById<View>(R.id.ivTargetCrosshair)
        val tvCoords = view.findViewById<TextView>(R.id.tvTargetCoords)
        val btnConfirm = view.findViewById<Button>(R.id.btnTargetConfirm)
        val btnCancel = view.findViewById<Button>(R.id.btnTargetCancel)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val currentSettings = BotConfig.getSettings(this)
        val isInDriver = currentSettings.activeProfileId == BotConfig.PROFILE_INDRIVER
        val rapidCfg = currentSettings.rapidConfigFor(currentSettings.activeProfileId)
        val baseX = if (isInDriver) {
            if (currentSettings.inDriverAcceptX > 0) currentSettings.inDriverAcceptX else 540
        } else {
            rapidCfg.tapX
        }
        val baseY = if (isInDriver) {
            if (currentSettings.inDriverAcceptY > 0) currentSettings.inDriverAcceptY else 1800
        } else {
            rapidCfg.tapY
        }
        val density = resources.displayMetrics.density
        val halfCrosshairPx = (28f * density).toInt()
        val startX = (baseX - halfCrosshairPx).coerceAtLeast(24)
        val startY = (baseY - halfCrosshairPx).coerceAtLeast(80)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = startY
        }
        pickerParams = params

        fun readCrosshairCenter(): Pair<Int, Int> {
            val loc = IntArray(2)
            ivCrosshair.getLocationOnScreen(loc)
            val w = if (ivCrosshair.width > 0) ivCrosshair.width else (halfCrosshairPx * 2)
            val h = if (ivCrosshair.height > 0) ivCrosshair.height else (halfCrosshairPx * 2)
            val cx = (loc[0] + w / 2).coerceAtLeast(1)
            val cy = (loc[1] + h / 2).coerceAtLeast(1)
            return cx to cy
        }

        fun refreshCoordsReadout() {
            val (cx, cy) = readCrosshairCenter()
            tvCoords.text = "X: $cx • Y: $cy"
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val dragListener = object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f
            private var dragging = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        dragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - initialTouchX).toInt()
                        val dy = (event.rawY - initialTouchY).toInt()
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            dragging = true
                        }
                        if (dragging) {
                            params.x = initialX + dx
                            params.y = initialY + dy
                            runCatching { wm.updateViewLayout(view, params) }
                            refreshCoordsReadout()
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        refreshCoordsReadout()
                        return true
                    }
                }
                return false
            }
        }

        view.setOnTouchListener(dragListener)
        ivCrosshair.setOnTouchListener(dragListener)

        btnConfirm.setOnClickListener {
            val (cx, cy) = readCrosshairCenter()
            val latest = BotConfig.getSettings(this)
            when (latest.activeProfileId) {
                BotConfig.PROFILE_INDRIVER -> {
                    BotConfig.saveSettings(
                        this,
                        latest.copy(
                            inDriverAcceptX = cx,
                            inDriverAcceptY = cy
                        )
                    )
                    showShortToast("Respaldo Aceptar inDriver fijado: ($cx, $cy).")
                }
                BotConfig.PROFILE_PEMIL -> {
                    OverlayPointerConfig.savePointerCoords(this, OverlayPointerKind.TAP, cx, cy)
                    showShortToast("Área TAP ${latest.activeProfileId} centrada en ($cx, $cy).")
                }
                BotConfig.PROFILE_MOVIL -> {
                    showShortToast("Móvil opera solo por accesibilidad (sin punteros).")
                }
                else -> {
                    val cfg = latest.rapidConfigFor(latest.activeProfileId)
                    BotConfig.saveRapidProfileConfig(
                        this,
                        latest.activeProfileId,
                        cfg.copy(tapX = cx, tapY = cy, directCoordinateMode = true)
                    )
                    showShortToast("Punto ${latest.activeProfileId} fijado: ($cx, $cy).")
                }
            }
            removeTargetPicker()
        }

        btnCancel.setOnClickListener {
            removeTargetPicker()
        }

        try {
            wm.addView(view, params)
            pickerView = view
            view.post { refreshCoordsReadout() }
        } catch (e: Exception) {
            pickerView = null
            showShortToast("No se pudo abrir la mira en pantalla: ${e.localizedMessage ?: "permiso"}")
        }
    }

    private fun removeTargetPicker() {
        pickerView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        pickerView = null
        pickerParams = null
    }

    private fun openMainApp() {
        runCatching {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }
    }

    private fun updateBubbleUi(
        settings: BotSettings,
        acceptedCount: Int,
        pointerBundle: OverlayPointerBundle,
    ) {
        val button = btnToggle ?: return
        val secondary = btnSecondary
        val title = tvTitle
        val counter = tvCounter ?: return

        val profileId = settings.activeProfileId
        val isInDriver = profileId == BotConfig.PROFILE_INDRIVER
        val isMovil = profileId == BotConfig.PROFILE_MOVIL
        val isPemil = profileId == BotConfig.PROFILE_PEMIL
        val isRapid = !isInDriver
        val enabled = settings.botEnabled

        val activeOverlayName = pointerBundle.profiles.firstOrNull { it.id == profileId }?.name
        val rapidCfg = settings.rapidConfigFor(profileId)
        title?.text = when {
            isInDriver -> getString(R.string.bubble_title_indriver)
            isMovil -> "Móvil (${settings.movilConfig.arrivalMinutes}m)"
            isPemil -> "Pemil (${settings.pemilConfig.burstTapCount}x)"
            else -> {
                val baseName = activeOverlayName ?: getString(R.string.bubble_title_rapid)
                if (rapidCfg.directCoordinateMode) "$baseName (${rapidCfg.tapX},${rapidCfg.tapY})" else baseName
            }
        }

        if (enabled) {
            button.text = getString(if (isRapid) R.string.bubble_armed else R.string.bubble_on)
            val green = ContextCompat.getColor(this, R.color.status_on_green)
            button.backgroundTintList = ColorStateList.valueOf(green)
        } else {
            button.text = getString(if (isRapid) R.string.bubble_paused else R.string.bubble_off)
            val red = ContextCompat.getColor(this, R.color.status_off_red)
            button.backgroundTintList = ColorStateList.valueOf(red)
        }

        if (secondary != null) {
            when {
                isInDriver -> {
                    secondary.text = "MODO: INDRIVER"
                    secondary.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(this, R.color.radar_surface_elevated)
                    )
                    secondary.setTextColor(ContextCompat.getColor(this, R.color.radar_lime))
                }
                isMovil -> {
                    secondary.text = "MÓVIL: ${settings.movilConfig.arrivalMinutes}m"
                    secondary.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(this, R.color.radar_surface_elevated)
                    )
                    secondary.setTextColor(ContextCompat.getColor(this, R.color.radar_cyan))
                }
                isPemil -> {
                    secondary.text = "PEMIL: ${settings.pemilConfig.burstTapCount}x"
                    secondary.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(this, R.color.radar_lime)
                    )
                    secondary.setTextColor(ContextCompat.getColor(this, R.color.radar_bg))
                }
                else -> {
                    val coordActive = rapidCfg.directCoordinateMode
                    secondary.text = getString(
                        if (coordActive) R.string.bubble_coord_on else R.string.bubble_coord_off
                    )
                    val bgColor = ContextCompat.getColor(
                        this,
                        if (coordActive) R.color.radar_cyan else R.color.radar_surface_elevated
                    )
                    val textColor = ContextCompat.getColor(
                        this,
                        if (coordActive) R.color.radar_bg else R.color.text_secondary
                    )
                    secondary.backgroundTintList = ColorStateList.valueOf(bgColor)
                    secondary.setTextColor(textColor)
                }
            }
        }

        counter.text = getString(
            if (isRapid) R.string.bubble_shots_format else R.string.bubble_counter_format,
            acceptedCount
        )

        btnSwipePointer?.let { pointerBtn ->
            val tintColor = ContextCompat.getColor(
                this,
                if (pointerBundle.panelExpanded) R.color.radar_lime else R.color.text_secondary
            )
            pointerBtn.imageTintList = ColorStateList.valueOf(tintColor)
        }

        renderProfileTabs(pointerBundle)
        renderPointerControls(pointerBundle)
        syncOverlayPointers(pointerBundle)
    }

    private fun startForegroundWithType(profile: BotProfile, botEnabled: Boolean, acceptedCount: Int) {
        val notification = buildNotification(profile, botEnabled, acceptedCount)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(profile: BotProfile, botEnabled: Boolean, acceptedCount: Int) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching {
            manager.notify(NOTIFICATION_ID, buildNotification(profile, botEnabled, acceptedCount))
        }
    }

    private fun buildNotification(profile: BotProfile, botEnabled: Boolean, acceptedCount: Int): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = when {
            profile == BotProfile.RAPID_FIRE && botEnabled ->
                getString(R.string.notif_text_rapid_armed, acceptedCount)
            profile == BotProfile.RAPID_FIRE ->
                getString(R.string.notif_text_rapid_paused, acceptedCount)
            botEnabled ->
                getString(R.string.notif_text_on, acceptedCount)
            else ->
                getString(R.string.notif_text_off, acceptedCount)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bot_driver_shield)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = getString(R.string.notif_channel_desc)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    override fun onDestroy() {
        activeInstance = null
        BotConfig.setBubbleRunning(false)
        serviceScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        removeTargetPicker()
        removeAllOverlayPointers()
        bubbleView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        bubbleView = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_OPEN_TARGET_PICKER = "com.indriverradar.bot.ACTION_OPEN_TARGET_PICKER"
        private const val CHANNEL_ID = "indriver_radar_bubble_channel"
        private const val NOTIFICATION_ID = 4001

        @Volatile
        private var activeInstance: WeakReference<FloatingBubbleService>? = null

        fun setAutomationPassThrough(passThrough: Boolean) {
            activeInstance?.get()?.applyAutomationPassThrough(passThrough)
        }
    }
}
