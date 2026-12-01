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
    private var tvTitle: TextView? = null
    private var tvCounter: TextView? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        BotConfig.init(this)
        createNotificationChannel()
        val initialSettings = BotConfig.getSettings(this)
        startForegroundWithType(
            profile = initialSettings.activeProfile,
            botEnabled = initialSettings.botEnabled,
            acceptedCount = BotConfig.acceptedCountFlow.value
        )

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

        // Mantiene sincronizada la apariencia de la burbuja y la notificación con BotConfig
        serviceScope.launch {
            combine(
                BotConfig.settingsFlow,
                BotConfig.acceptedCountFlow
            ) { settings, acceptedCount ->
                Triple(settings.activeProfile, settings.botEnabled, acceptedCount)
            }.collect { (profile, enabled, count) ->
                updateBubbleUi(profile, enabled, count)
                updateNotification(profile, enabled, count)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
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
                            if (v.id == R.id.btnBubbleToggle) {
                                v.performClick()
                            } else {
                                openMainApp()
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

        btnToggle?.setOnClickListener {
            val current = BotConfig.getSettings(this).botEnabled
            BotConfig.setBotEnabled(this, !current)
        }

        btnClose.setOnClickListener {
            stopSelf()
        }

        val currentSettings = BotConfig.getSettings(this)
        updateBubbleUi(
            currentSettings.activeProfile,
            currentSettings.botEnabled,
            BotConfig.acceptedCountFlow.value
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

    private fun openMainApp() {
        runCatching {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }
    }

    private fun updateBubbleUi(profile: BotProfile, enabled: Boolean, acceptedCount: Int) {
        val button = btnToggle ?: return
        val title = tvTitle
        val counter = tvCounter ?: return

        val isRapid = profile == BotProfile.RAPID_FIRE
        title?.text = getString(
            if (isRapid) R.string.bubble_title_rapid else R.string.bubble_title_indriver
        )

        if (enabled) {
            button.text = getString(if (isRapid) R.string.bubble_armed else R.string.bubble_on)
            val green = ContextCompat.getColor(this, R.color.status_on_green)
            button.backgroundTintList = ColorStateList.valueOf(green)
        } else {
            button.text = getString(if (isRapid) R.string.bubble_paused else R.string.bubble_off)
            val red = ContextCompat.getColor(this, R.color.status_off_red)
            button.backgroundTintList = ColorStateList.valueOf(red)
        }
        counter.text = getString(
            if (isRapid) R.string.bubble_shots_format else R.string.bubble_counter_format,
            acceptedCount
        )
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
        bubbleView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        bubbleView = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "indriver_radar_bubble_channel"
        private const val NOTIFICATION_ID = 4001
    }
}
