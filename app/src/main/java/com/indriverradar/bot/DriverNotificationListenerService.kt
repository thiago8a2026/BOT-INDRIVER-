package com.indriverradar.bot

import android.app.Notification
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * Listener de notificaciones que detecta alertas de servicio de "DRIVER TU TAXI BGA"
 * ("SERVICIO DISPONIBLE", "Confirmar Servicio", alertas de servicio nuevo) sin exigir Accesibilidad:
 * - Intenta traer al frente "DRIVER TU TAXI BGA" mediante PendingIntent o getLaunchIntentForPackage.
 * - Publica la alerta hacia FloatingBubbleService para parpadeo/color, sonido/vibración y botón directo.
 * - Aplica bloqueo anti-rebote de 30 s tras disparar el salto o detectar rechazo / "NO DISPONIBLE" / baneo.
 */
class DriverNotificationListenerService : NotificationListenerService() {

    @Volatile
    private var lastAlertFingerprint: String? = null

    @Volatile
    private var lastAlertFingerprintUntilMs: Long = 0L

    override fun onListenerConnected() {
        super.onListenerConnected()
        listenerConnected = true
        BotConfig.init(this)
        BotConfig.setNotificationListenerConnected(true)
        LicenseSessionGuard.ensureStarted(this)
        LicenseSessionGuard.revalidateAsync(this)
        Log.i(TAG, "DriverNotificationListenerService conectado")
    }

    override fun onListenerDisconnected() {
        listenerConnected = false
        BotConfig.setNotificationListenerConnected(false)
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        listenerConnected = false
        BotConfig.setNotificationListenerConnected(false)
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val notifPkg = sbn.packageName?.trim().orEmpty()
        if (notifPkg.isEmpty() || notifPkg == packageName) return

        BotConfig.init(this)
        LicenseSessionGuard.ensureStarted(this)
        if (!LicenseSessionGuard.isOperationAuthorized()) {
            BotConfig.setBotEnabled(this, false)
            return
        }

        val settings = BotConfig.getSettings(this)
            .effectiveRapidSettings(BotConfig.PROFILE_RAPID_FIRE)
        if (!settings.botEnabled) return

        val notification = sbn.notification ?: return
        val texts = extractNotificationTexts(notification)
        if (texts.isEmpty()) return

        val now = System.currentTimeMillis()

        // Bloqueo de 30 segundos ante rechazo, "NO DISPONIBLE" o "QUEDAS BANEADO POR 30 SEGUNDOS"
        if (RapidFireEngine.containsUnavailableState(texts)) {
            BotConfig.clearActiveServiceAlert()
            BotConfig.activateAlertLockout(
                lockoutMs = settings.rapidLockoutCooldownMs,
                reason = "NO DISPONIBLE / Baneo 30s",
                nowMs = now
            )
            return
        }

        val appLabel = resolveAppLabel(notifPkg)
        val keywords = RapidFireEngine.parseTriggerKeywords(settings.rapidTriggerText)
        val isServiceAlert = RapidFireEngine.isIncomingNotificationServiceAlert(
            texts = texts,
            notificationPackage = notifPkg,
            appLabel = appLabel,
            configuredTargetPackage = settings.rapidTargetPackage,
            keywords = keywords
        )
        if (!isServiceAlert) return

        // Guardamos el paquete detectado para habilitar el botón directo en la burbuja
        BotConfig.setLastDetectedDriverPackage(this, notifPkg)

        // Anti-rebote de 30s tras salto previo o rechazo/baneo
        if (BotConfig.isAlertLockoutActive(now)) {
            return
        }

        val fingerprint = "$notifPkg|${texts.joinToString("|")}".hashCode().toString()
        if (fingerprint == lastAlertFingerprint && now < lastAlertFingerprintUntilMs) {
            return
        }

        val safeLockout = settings.rapidLockoutCooldownMs.coerceAtLeast(BotConfig.DEFAULT_RAPID_LOCKOUT_MS)
        lastAlertFingerprint = fingerprint
        lastAlertFingerprintUntilMs = now + safeLockout

        // Activar pausa anti-rebote de 30 segundos para evitar reabrir en bucle por la misma alerta
        BotConfig.activateAlertLockout(
            lockoutMs = safeLockout,
            reason = "Alerta TU TAXI BGA detectada",
            nowMs = now
        )

        val alertTitle = texts.firstOrNull().orEmpty().ifEmpty { "SERVICIO DISPONIBLE" }
        val alertBody = texts.drop(1).joinToString(" • ")

        val count = BotConfig.incrementAcceptedCount()
        BotConfig.publishServiceAlert(
            packageName = notifPkg,
            title = alertTitle,
            message = alertBody,
            contentIntent = notification.contentIntent,
            nowMs = now
        )

        val jumped = BotConfig.launchDriverAppOrIntent(
            context = this,
            contentIntent = notification.contentIntent,
            explicitPackageName = notifPkg
        )

        val statusSummary = if (jumped) {
            "Salto a TU TAXI BGA (#$count) • Anti-rebote ${safeLockout / 1000}s"
        } else {
            "Alerta #$count lista en burbuja • Toca IR A TU TAXI BGA"
        }
        BotConfig.updateLastOfferSummary(statusSummary)
        Log.i(TAG, statusSummary)
    }

    private fun resolveAppLabel(pkg: String): String {
        return runCatching {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault("")
    }

    private fun extractNotificationTexts(notification: Notification): List<String> {
        val out = mutableListOf<String>()
        val extras = notification.extras
        if (extras != null) {
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { line ->
                line?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            }
        }
        notification.tickerText?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() && !out.contains(it) }
            ?.let { out.add(it) }
        return out
    }

    override fun onUnbind(intent: Intent?): Boolean {
        listenerConnected = false
        BotConfig.setNotificationListenerConnected(false)
        return super.onUnbind(intent)
    }

    companion object {
        private const val TAG = "DriverNotifListener"

        @Volatile
        private var listenerConnected = false

        fun isConnected(): Boolean = listenerConnected
    }
}
