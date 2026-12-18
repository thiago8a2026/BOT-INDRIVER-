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
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Servicio en primer plano que muestra la burbuja flotante general (sin punteros):
 * - Control ACTIVO/PAUSADO y acceso directo a ajustes de Notificaciones (NOTIF) y Accesibilidad (ACC).
 * - Al llegar una alerta de servicio, parpadea cambiando de color con sonido/vibración corta
 *   y habilita un botón directo para saltar al instante a "DRIVER TU TAXI BGA".
 */
class FloatingBubbleService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var bubbleView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var btnToggle: Button? = null
    private var btnNotifStatus: Button? = null
    private var btnAccStatus: Button? = null
    private var btnJumpApp: Button? = null
    private var tvTitle: TextView? = null
    private var tvCounter: TextView? = null

    private var accessibilityManager: AccessibilityManager? = null
    private val accessibilityStateListener = AccessibilityManager.AccessibilityStateChangeListener {
        BotConfig.syncAccessibilityState(this)
    }

    private var lastHandledAlertId: Long = 0L
    private var alertFlashJob: Job? = null
    private var isAlertFlashHighlighted: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        BotConfig.init(this)
        val initialNotifActive = BotConfig.syncNotificationListenerState(this)
        val initialAccActive = BotConfig.syncAccessibilityState(this)
        LicenseSessionGuard.ensureStarted(this)
        createNotificationChannel()
        val initialSettings = BotConfig.getSettings(this)
        startForegroundWithType(
            botEnabled = initialSettings.botEnabled,
            acceptedCount = BotConfig.acceptedCountFlow.value,
            notifActive = initialNotifActive,
            accActive = initialAccActive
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

        accessibilityManager = (getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)?.also {
            it.addAccessibilityStateChangeListener(accessibilityStateListener)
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

        // Sincroniza burbuja, permisos NOTIF/ACC y alertas entrantes en tiempo real
        serviceScope.launch {
            combine(
                BotConfig.settingsFlow,
                BotConfig.acceptedCountFlow,
                BotConfig.notificationListenerConnectedFlow,
                BotConfig.accessibilityConnectedFlow,
                BotConfig.activeServiceAlertFlow
            ) { settings, acceptedCount, notifConnected, accConnected, alertState ->
                BubbleRenderSnapshot(
                    settings = settings,
                    acceptedCount = acceptedCount,
                    notifActive = notifConnected || BotConfig.isNotificationListenerEnabled(this@FloatingBubbleService),
                    accActive = accConnected || BotConfig.isAccessibilityServiceEnabled(this@FloatingBubbleService),
                    alertState = alertState
                )
            }.collect { snapshot ->
                if (snapshot.alertState.active && snapshot.alertState.alertId != lastHandledAlertId) {
                    lastHandledAlertId = snapshot.alertState.alertId
                    triggerIncomingAlertFeedback()
                } else if (!snapshot.alertState.active) {
                    stopAlertFlash()
                }
                updateBubbleUi(
                    settings = snapshot.settings,
                    acceptedCount = snapshot.acceptedCount,
                    notifActive = snapshot.notifActive,
                    accActive = snapshot.accActive,
                    alertState = snapshot.alertState
                )
                updateNotification(
                    botEnabled = snapshot.settings.botEnabled,
                    acceptedCount = snapshot.acceptedCount,
                    notifActive = snapshot.notifActive,
                    accActive = snapshot.accActive
                )
            }
        }
    }

    private data class BubbleRenderSnapshot(
        val settings: BotSettings,
        val acceptedCount: Int,
        val notifActive: Boolean,
        val accActive: Boolean,
        val alertState: DriverServiceAlertState,
    )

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
        BotConfig.syncNotificationListenerState(this)
        BotConfig.syncAccessibilityState(this)
        ensureBubbleOnMainThread()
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
        btnNotifStatus = view.findViewById(R.id.btnBubbleNotifStatus)
        btnAccStatus = view.findViewById(R.id.btnBubbleAccStatus)
        btnJumpApp = view.findViewById(R.id.btnBubbleJumpApp)
        tvTitle = view.findViewById(R.id.tvBubbleTitle)
        tvCounter = view.findViewById(R.id.tvBubbleCounter)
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
                                R.id.btnBubbleNotifStatus,
                                R.id.btnBubbleAccStatus,
                                R.id.btnBubbleJumpApp -> v.performClick()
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
        btnNotifStatus?.setOnTouchListener(dragTouchListener)
        btnAccStatus?.setOnTouchListener(dragTouchListener)
        btnJumpApp?.setOnTouchListener(dragTouchListener)

        btnToggle?.setOnClickListener {
            val current = BotConfig.getSettings(this).botEnabled
            BotConfig.setBotEnabled(this, !current)
        }

        btnNotifStatus?.setOnClickListener {
            openNotificationListenerSettings()
        }

        btnAccStatus?.setOnClickListener {
            openAccessibilitySettings()
        }

        btnJumpApp?.setOnClickListener {
            stopAlertFlash()
            BotConfig.clearActiveServiceAlert()
            val launched = BotConfig.launchDriverAppOrIntent(this)
            if (!launched) {
                Toast.makeText(
                    this,
                    "Configura el package name o espera una notificación de DRIVER TU TAXI BGA.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        btnClose.setOnClickListener {
            stopSelf()
        }

        val currentSettings = BotConfig.getSettings(this)
        val notifActive = BotConfig.syncNotificationListenerState(this)
        val accActive = BotConfig.syncAccessibilityState(this)
        updateBubbleUi(
            settings = currentSettings,
            acceptedCount = BotConfig.acceptedCountFlow.value,
            notifActive = notifActive,
            accActive = accActive,
            alertState = BotConfig.activeServiceAlertFlow.value
        )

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

    private fun triggerIncomingAlertFeedback() {
        playShortAlertTone()
        vibrateShort()
        startAlertFlash()
    }

    private fun playShortAlertTone() {
        runCatching {
            val toneGen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP2, 180)
            mainHandler.postDelayed({ runCatching { toneGen.release() } }, 280L)
        }
    }

    private fun vibrateShort() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                val vibrator = vm?.defaultVibrator
                vibrator?.vibrate(VibrationEffect.createOneShot(180L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(VibrationEffect.createOneShot(180L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(180L)
                }
            }
        }
    }

    private fun startAlertFlash() {
        alertFlashJob?.cancel()
        alertFlashJob = serviceScope.launch {
            var ticks = 0
            while (isActive && ticks < ALERT_FLASH_TICKS) {
                isAlertFlashHighlighted = (ticks % 2 == 0)
                applyAlertVisualHighlight(
                    highlighted = isAlertFlashHighlighted,
                    alertActive = BotConfig.activeServiceAlertFlow.value.active
                )
                ticks++
                delay(ALERT_FLASH_INTERVAL_MS)
            }
            isAlertFlashHighlighted = false
            applyAlertVisualHighlight(
                highlighted = false,
                alertActive = BotConfig.activeServiceAlertFlow.value.active
            )
        }
    }

    private fun stopAlertFlash() {
        alertFlashJob?.cancel()
        alertFlashJob = null
        isAlertFlashHighlighted = false
        applyAlertVisualHighlight(highlighted = false, alertActive = false)
    }

    private fun applyAlertVisualHighlight(highlighted: Boolean, alertActive: Boolean) {
        val view = bubbleView ?: return
        val density = resources.displayMetrics.density
        if (highlighted || alertActive) {
            val strokeColor = ContextCompat.getColor(
                this,
                if (highlighted) R.color.radar_lime else R.color.status_warn_amber
            )
            val fillColor = if (highlighted) 0xEE1E2D12.toInt() else 0xEE221E0E.toInt()
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * density
                setColor(fillColor)
                setStroke((2.5f * density).toInt(), strokeColor)
            }
            btnJumpApp?.let { jumpBtn ->
                jumpBtn.backgroundTintList = ColorStateList.valueOf(strokeColor)
                jumpBtn.setTextColor(ContextCompat.getColor(this, R.color.radar_bg))
            }
        } else {
            view.setBackgroundResource(R.drawable.bg_bubble_pill)
            btnJumpApp?.let { jumpBtn ->
                jumpBtn.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.radar_cyan)
                )
                jumpBtn.setTextColor(ContextCompat.getColor(this, R.color.radar_bg))
            }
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

    private fun openMainApp() {
        runCatching {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }
    }

    private fun openNotificationListenerSettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }.onFailure {
            Toast.makeText(
                this,
                "No se pudieron abrir los ajustes de Notificaciones.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun openAccessibilitySettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }.onFailure {
            Toast.makeText(
                this,
                "No se pudieron abrir los ajustes de Accesibilidad.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun updateBubbleUi(
        settings: BotSettings,
        acceptedCount: Int,
        notifActive: Boolean,
        accActive: Boolean,
        alertState: DriverServiceAlertState,
    ) {
        val button = btnToggle ?: return
        val notifButton = btnNotifStatus
        val accButton = btnAccStatus
        val jumpButton = btnJumpApp
        val title = tvTitle
        val counter = tvCounter ?: return

        title?.text = if (alertState.active && alertState.title.isNotEmpty()) {
            alertState.title
        } else {
            getString(R.string.bubble_title_rapid)
        }

        if (settings.botEnabled) {
            button.text = getString(R.string.bubble_armed)
            button.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.status_on_green)
            )
        } else {
            button.text = getString(R.string.bubble_paused)
            button.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.status_off_red)
            )
        }

        if (notifButton != null) {
            notifButton.text = getString(
                if (notifActive) R.string.bubble_notif_active else R.string.bubble_notif_inactive
            )
            notifButton.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    this,
                    if (notifActive) R.color.status_on_green else R.color.status_off_red
                )
            )
        }

        if (accButton != null) {
            accButton.text = getString(
                if (accActive) R.string.bubble_acc_active else R.string.bubble_acc_inactive
            )
            accButton.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    this,
                    if (accActive) R.color.status_on_green else R.color.radar_surface_elevated
                )
            )
        }

        if (jumpButton != null) {
            val targetPkg = BotConfig.resolveTargetPackage(this)
            val showJump = alertState.active || alertState.contentIntent != null || targetPkg.isNotEmpty()
            jumpButton.visibility = if (showJump) View.VISIBLE else View.GONE
            jumpButton.text = getString(
                if (alertState.active) R.string.bubble_jump_alert_now else R.string.bubble_jump_app
            )
        }

        applyAlertVisualHighlight(
            highlighted = isAlertFlashHighlighted,
            alertActive = alertState.active
        )

        counter.text = getString(R.string.bubble_shots_format, acceptedCount)

        val view = bubbleView
        val params = layoutParams
        if (view != null && params != null) {
            view.post { clampBubbleInsideScreen(view, params) }
        }
    }

    private fun startForegroundWithType(
        botEnabled: Boolean,
        acceptedCount: Int,
        notifActive: Boolean,
        accActive: Boolean,
    ) {
        val notification = buildNotification(botEnabled, acceptedCount, notifActive, accActive)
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

    private fun updateNotification(
        botEnabled: Boolean,
        acceptedCount: Int,
        notifActive: Boolean,
        accActive: Boolean,
    ) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching {
            manager.notify(
                NOTIFICATION_ID,
                buildNotification(botEnabled, acceptedCount, notifActive, accActive)
            )
        }
    }

    private fun buildNotification(
        botEnabled: Boolean,
        acceptedCount: Int,
        notifActive: Boolean,
        accActive: Boolean,
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notifLabel = getString(if (notifActive) R.string.bubble_notif_active else R.string.bubble_notif_inactive)
        val accLabel = getString(if (accActive) R.string.bubble_acc_active else R.string.bubble_acc_inactive)
        val statusPair = "$notifLabel • $accLabel"
        val contentText = if (botEnabled) {
            getString(R.string.notif_text_rapid_armed, acceptedCount, statusPair)
        } else {
            getString(R.string.notif_text_rapid_paused, acceptedCount, statusPair)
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
        alertFlashJob?.cancel()
        alertFlashJob = null
        accessibilityManager?.removeAccessibilityStateChangeListener(accessibilityStateListener)
        accessibilityManager = null
        BotConfig.setBubbleRunning(false)
        serviceScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        bubbleView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        bubbleView = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "indriver_radar_bubble_channel"
        private const val NOTIFICATION_ID = 4001
        private const val ALERT_FLASH_TICKS = 16
        private const val ALERT_FLASH_INTERVAL_MS = 350L
    }
}
