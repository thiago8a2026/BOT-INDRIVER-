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
import android.widget.Button
import android.widget.ImageButton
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
import kotlin.math.abs

/**
 * Servicio en primer plano que dibuja la burbuja flotante (Overlay) movible
 * para activar/desactivar rápidamente el bot y consultar los viajes aceptados.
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

    private var pickerView: View? = null
    private var pickerParams: WindowManager.LayoutParams? = null

    private var swipePointerView: View? = null
    private var swipePointerParams: WindowManager.LayoutParams? = null
    @Volatile
    private var manualSwipeInFlight: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        BotConfig.init(this)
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

        // Mantiene sincronizados ambos controles de la burbuja y la notificación con BotConfig
        serviceScope.launch {
            combine(
                BotConfig.settingsFlow,
                BotConfig.acceptedCountFlow
            ) { settings, acceptedCount ->
                settings to acceptedCount
            }.collect { (settings, count) ->
                updateBubbleUi(settings, count)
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
            x = 40
            y = 220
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
                            runCatching { windowManager?.updateViewLayout(view, params) }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!isDragging) {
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
            if (current.activeProfile == BotProfile.RAPID_FIRE) {
                BotConfig.setRapidDirectCoordinateMode(this, !current.rapidDirectCoordinateMode)
            } else {
                BotConfig.setActiveProfile(this, BotProfile.RAPID_FIRE)
            }
        }

        btnSwipePointer?.setOnClickListener {
            val current = BotConfig.getSettings(this)
            val nextEnabled = !current.swipePointerEnabled
            BotConfig.setSwipePointerEnabled(this, nextEnabled)
            Toast.makeText(
                this,
                if (nextEnabled) "Puntero manual activado" else "Puntero manual oculto",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnPickPoint.setOnClickListener {
            ensureTargetPickerOnMainThread()
        }

        btnClose.setOnClickListener {
            stopSelf()
        }

        val currentSettings = BotConfig.getSettings(this)
        updateBubbleUi(currentSettings, BotConfig.acceptedCountFlow.value)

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
        val isInDriver = currentSettings.activeProfile == BotProfile.INDRIVER
        val baseX = if (isInDriver) {
            if (currentSettings.inDriverAcceptX > 0) currentSettings.inDriverAcceptX else 540
        } else {
            currentSettings.rapidTapX
        }
        val baseY = if (isInDriver) {
            if (currentSettings.inDriverAcceptY > 0) currentSettings.inDriverAcceptY else 1800
        } else {
            currentSettings.rapidTapY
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
            if (latest.activeProfile == BotProfile.INDRIVER) {
                BotConfig.saveSettings(
                    this,
                    latest.copy(
                        inDriverAcceptX = cx,
                        inDriverAcceptY = cy
                    )
                )
                Toast.makeText(
                    this,
                    "Respaldo Aceptar inDriver fijado: ($cx, $cy).",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                BotConfig.saveSettings(
                    this,
                    latest.copy(
                        rapidTapX = cx,
                        rapidTapY = cy,
                        rapidDirectCoordinateMode = true
                    )
                )
                Toast.makeText(
                    this,
                    "Punto capturado: ($cx, $cy). Modo coordenada activado.",
                    Toast.LENGTH_SHORT
                ).show()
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
            Toast.makeText(
                this,
                "No se pudo abrir la mira en pantalla: ${e.localizedMessage ?: "permiso requerido"}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun removeTargetPicker() {
        pickerView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        pickerView = null
        pickerParams = null
    }

    private fun ensureSwipePointerOnMainThread() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (swipePointerView == null && Settings.canDrawOverlays(this)) {
                setupSwipePointer()
            }
        } else {
            mainHandler.post {
                if (swipePointerView == null && Settings.canDrawOverlays(this)) {
                    setupSwipePointer()
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun setupSwipePointer() {
        if (swipePointerView != null) return

        val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager).also {
            windowManager = it
        }
        val themedContext = ContextThemeWrapper(this, R.style.Theme_InDriverRadarBot)
        val view = LayoutInflater.from(themedContext).inflate(R.layout.layout_swipe_pointer, null)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(720)
        val screenHeight = dm.heightPixels.coerceAtLeast(1280)
        val density = dm.density
        val pointerSizePx = (48f * density).toInt().coerceAtLeast(48)
        val halfPointerPx = pointerSizePx / 2

        val currentSettings = BotConfig.getSettings(this)
        val targetCenterX = if (currentSettings.swipePointerX > 0) {
            currentSettings.swipePointerX
        } else {
            (screenWidth * 0.86f).toInt()
        }.coerceIn(halfPointerPx, (screenWidth - halfPointerPx).coerceAtLeast(halfPointerPx))
        val targetCenterY = if (currentSettings.swipePointerY > 0) {
            currentSettings.swipePointerY
        } else {
            (screenHeight * 0.84f).toInt()
        }.coerceIn(halfPointerPx, (screenHeight - halfPointerPx).coerceAtLeast(halfPointerPx))

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (targetCenterX - halfPointerPx).coerceAtLeast(0)
            y = (targetCenterY - halfPointerPx).coerceAtLeast(0)
        }
        swipePointerParams = params

        fun readPointerCenter(): Pair<Int, Int> {
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            val w = if (view.width > 0) view.width else pointerSizePx
            val h = if (view.height > 0) view.height else pointerSizePx
            val cx = (loc[0] + w / 2).coerceAtLeast(1)
            val cy = (loc[1] + h / 2).coerceAtLeast(1)
            return cx to cy
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        view.setOnTouchListener(object : View.OnTouchListener {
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
                            val w = if (view.width > 0) view.width else pointerSizePx
                            val h = if (view.height > 0) view.height else pointerSizePx
                            params.x = (initialX + dx).coerceIn(0, (screenWidth - w).coerceAtLeast(0))
                            params.y = (initialY + dy).coerceIn(0, (screenHeight - h).coerceAtLeast(0))
                            runCatching { wm.updateViewLayout(view, params) }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        val (cx, cy) = readPointerCenter()
                        if (isDragging) {
                            BotConfig.saveSwipePointerCoords(this@FloatingBubbleService, cx, cy)
                            Toast.makeText(
                                this@FloatingBubbleService,
                                "Puntero swipe fijado (Y: $cy)",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            BotConfig.saveSwipePointerCoords(this@FloatingBubbleService, cx, cy)
                            triggerManualSwipeFromPointer(cy)
                        }
                        return true
                    }
                }
                return false
            }
        })

        try {
            wm.addView(view, params)
            swipePointerView = view
        } catch (e: Exception) {
            swipePointerView = null
            swipePointerParams = null
            Toast.makeText(
                this,
                "No se pudo mostrar el puntero de deslizamiento: ${e.localizedMessage ?: "error"}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun triggerManualSwipeFromPointer(centerY: Int) {
        if (manualSwipeInFlight) return
        val view = swipePointerView ?: return
        val params = swipePointerParams ?: return
        val wm = windowManager ?: return

        manualSwipeInFlight = true
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        view.alpha = 0.45f
        runCatching { wm.updateViewLayout(view, params) }

        mainHandler.postDelayed({
            val dispatched = InDriverAccessibilityService.triggerManualQuickOfferSwipe(centerY.toFloat()) {
                restorePointerTouchability()
            }
            if (!dispatched) {
                restorePointerTouchability()
                Toast.makeText(
                    this@FloatingBubbleService,
                    "Activa Accesibilidad de ANTHI para deslizar con el puntero.",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                mainHandler.postDelayed({ restorePointerTouchability() }, 450L)
            }
        }, 35L)
    }

    private fun restorePointerTouchability() {
        manualSwipeInFlight = false
        val view = swipePointerView ?: return
        val params = swipePointerParams ?: return
        val wm = windowManager ?: return
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        view.alpha = 1.0f
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun removeSwipePointer() {
        manualSwipeInFlight = false
        swipePointerView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        swipePointerView = null
        swipePointerParams = null
    }

    private fun openMainApp() {
        runCatching {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }
    }

    private fun updateBubbleUi(settings: BotSettings, acceptedCount: Int) {
        val button = btnToggle ?: return
        val secondary = btnSecondary
        val title = tvTitle
        val counter = tvCounter ?: return

        val isRapid = settings.activeProfile == BotProfile.RAPID_FIRE
        val enabled = settings.botEnabled

        title?.text = if (isRapid) {
            if (settings.rapidDirectCoordinateMode) {
                "${getString(R.string.bubble_title_rapid)} (${settings.rapidTapX},${settings.rapidTapY})"
            } else {
                getString(R.string.bubble_title_rapid)
            }
        } else {
            getString(R.string.bubble_title_indriver)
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
            if (isRapid) {
                val coordActive = settings.rapidDirectCoordinateMode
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
            } else {
                secondary.text = getString(R.string.bubble_profile_switch_indriver)
                secondary.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.radar_surface_elevated)
                )
                secondary.setTextColor(ContextCompat.getColor(this, R.color.radar_lime))
            }
        }

        counter.text = getString(
            if (isRapid) R.string.bubble_shots_format else R.string.bubble_counter_format,
            acceptedCount
        )

        btnSwipePointer?.let { pointerBtn ->
            if (!isRapid) {
                pointerBtn.visibility = View.VISIBLE
                val tintColor = ContextCompat.getColor(
                    this,
                    if (settings.swipePointerEnabled) R.color.radar_lime else R.color.text_secondary
                )
                pointerBtn.imageTintList = ColorStateList.valueOf(tintColor)
            } else {
                pointerBtn.visibility = View.GONE
            }
        }

        if (!isRapid && settings.swipePointerEnabled) {
            ensureSwipePointerOnMainThread()
        } else {
            removeSwipePointer()
        }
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
            .setSmallIcon(android.R.drawable.ic_menu_compass)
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
        BotConfig.setBubbleRunning(false)
        serviceScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        removeTargetPicker()
        removeSwipePointer()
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
    }
}
