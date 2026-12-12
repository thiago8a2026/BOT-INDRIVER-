package com.indriverradar.bot

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * Servicio de accesibilidad exclusivo para el flujo DRIVER TU TAXI BGA / Servicios Disponibles / Confirmar Servicio:
 * - Detección 100% sin punteros y sin ráfagas de toques ciegos.
 * - Detecta notificaciones/tarjetas de "SERVICIO DISPONIBLE" y las abre con una única acción limpia.
 * - Detecta "Confirmar Servicio" (ej. "PRUEBAS PORVENIR") sin tocar "3", "5", "7" ni "RECHAZAR SERVICIO".
 * - Aplica bloqueo automático de 30 segundos tras rechazo o aviso "QUEDAS BANEADO POR 30 SEGUNDOS" / "NO DISPONIBLE".
 * - Sincroniza en tiempo real el estado ACC: ACTIVO / INACTIVO en la app y en la burbuja flotante.
 */
class InDriverAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var serviceActive = false

    @Volatile
    private var lastAlertFingerprint: String? = null

    @Volatile
    private var lastOpenedSignature: String? = null

    @Volatile
    private var lastObservedStatusTag: String? = null

    @Volatile
    private var highPriorityArmedUntilMs: Long = 0L

    @Volatile
    private var postOpenHoldUntilMs: Long = 0L

    @Volatile
    private var unavailableLockUntilMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceActive = true
        activeInstance = WeakReference(this)
        BotConfig.init(this)
        BotConfig.setAccessibilityConnected(true)
        LicenseSessionGuard.ensureStarted(this)
        LicenseSessionGuard.revalidateAsync(this)
        Log.i(TAG, "InDriverAccessibilityService conectado")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        serviceActive = false
        activeInstance = null
        BotConfig.setAccessibilityConnected(false)
        resetActiveModuleRuntimeState()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !serviceActive) return

        LicenseSessionGuard.ensureStarted(this)
        if (!LicenseSessionGuard.isOperationAuthorized()) {
            resetActiveModuleRuntimeState()
            BotConfig.setBotEnabled(this, false)
            return
        }

        val settings = BotConfig.getSettings(this)
            .effectiveRapidSettings(BotConfig.PROFILE_RAPID_FIRE)
        if (!settings.botEnabled) return

        handleDriverFlowEvent(event, settings)
    }

    private fun resetActiveModuleRuntimeState() {
        highPriorityArmedUntilMs = 0L
        postOpenHoldUntilMs = 0L
        unavailableLockUntilMs = 0L
        lastAlertFingerprint = null
        lastOpenedSignature = null
        lastObservedStatusTag = null
    }

    private fun handleDriverFlowEvent(event: AccessibilityEvent, settings: BotSettings) {
        val type = event.eventType
        val now = System.currentTimeMillis()
        val keywords = RapidFireEngine.parseTriggerKeywords(settings.rapidTriggerText)

        // 0) Si el usuario pulsa "RECHAZAR SERVICIO", pausar detección 30 segundos inmediatamente
        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            if (isRejectionClickEvent(event)) {
                activateLockout(now, settings.rapidLockoutCooldownMs, "Servicio rechazado")
            }
            return
        }

        // 1) Detección por notificación / alerta entrante ("SERVICIO DISPONIBLE")
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val notifTexts = extractNotificationTexts(event)
            if (notifTexts.isEmpty()) return

            if (RapidFireEngine.containsUnavailableState(notifTexts)) {
                activateLockout(now, settings.rapidLockoutCooldownMs, "NO DISPONIBLE / Baneo 30s")
                return
            }

            if (RapidFireEngine.isLockoutActive(now, unavailableLockUntilMs)) return

            val eventPkg = event.packageName?.toString()
            if (!RapidFireEngine.isTopServiceAlert(notifTexts, eventPkg, settings.rapidTargetPackage, keywords)) {
                return
            }

            val alertFingerprint = notifTexts.joinToString("|").hashCode().toString()
            if (alertFingerprint == lastAlertFingerprint && now < postOpenHoldUntilMs) {
                return
            }

            lastAlertFingerprint = alertFingerprint
            highPriorityArmedUntilMs = now + ALERT_ARM_WINDOW_MS
            postOpenHoldUntilMs = now + POST_OPEN_HOLD_MS

            val notification = event.parcelableData as? Notification
            val openedFromNotif = runCatching {
                notification?.contentIntent?.let { pi ->
                    pi.send()
                    true
                } ?: false
            }.getOrDefault(false)

            reportAsync {
                if (openedFromNotif) {
                    val count = BotConfig.incrementAcceptedCount()
                    BotConfig.updateLastOfferSummary("SERVICIO DISPONIBLE abierto (#$count) • Esperando Confirmar Servicio")
                } else {
                    BotConfig.updateLastOfferSummary("SERVICIO DISPONIBLE detectado • Abriendo tarjeta")
                }
            }
            return
        }

        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }

        if (RapidFireEngine.isLockoutActive(now, unavailableLockUntilMs)) {
            return
        }

        val eventPkg = event.packageName?.toString()
        val root = rootInActiveWindow ?: return
        val rootPkg = root.packageName?.toString()

        // 2) Banner heads-up en SystemUI
        if (eventPkg == SYSTEM_UI_PACKAGE && rootPkg == SYSTEM_UI_PACKAGE) {
            val headTexts = mutableListOf<String>()
            val headScan = runCatching {
                RapidFireEngine.scanAlertWindow(
                    root = root,
                    keywords = keywords,
                    allowSingleCardFallback = true,
                    collectedTextsOut = headTexts
                )
            }.getOrNull() ?: return

            if (headScan.isUnavailable) {
                activateLockout(now, settings.rapidLockoutCooldownMs, "NO DISPONIBLE / Baneo 30s")
                return
            }
            if (headScan.isConfirmServiceScreen || headScan.isActiveRideScreen) {
                return
            }

            val isAlert = RapidFireEngine.isTopServiceAlert(
                texts = headTexts,
                eventPackage = eventPkg,
                configuredTargetPackage = settings.rapidTargetPackage,
                keywords = keywords
            )
            if (!isAlert && now >= highPriorityArmedUntilMs) return
            if (now < postOpenHoldUntilMs || headScan.signature == lastOpenedSignature) return

            val openNode = headScan.firstOpenActionNode ?: return
            if (runCatching { RapidFireEngine.tryClickNodeOrAncestor(openNode) }.getOrDefault(false)) {
                lastOpenedSignature = headScan.signature
                postOpenHoldUntilMs = now + POST_OPEN_HOLD_MS
                highPriorityArmedUntilMs = 0L
                reportAsync {
                    val count = BotConfig.incrementAcceptedCount()
                    BotConfig.updateLastOfferSummary("Tarjeta abierta (#$count) • Esperando Confirmar Servicio")
                }
            }
            return
        }

        // 3) Ventana de DRIVER TU TAXI BGA (Servicios Disponibles / Tarjeta emergente / Confirmar Servicio / Bloqueo 30s)
        val windowTexts = mutableListOf<String>()
        val scan = runCatching {
            RapidFireEngine.scanAlertWindow(
                root = root,
                keywords = keywords,
                allowSingleCardFallback = (now < highPriorityArmedUntilMs),
                collectedTextsOut = windowTexts
            )
        }.getOrNull() ?: return

        if (!RapidFireEngine.isDriverFlowContext(
                configuredPackage = settings.rapidTargetPackage,
                eventPackage = eventPkg,
                rootPackage = rootPkg,
                texts = windowTexts
            )
        ) {
            return
        }

        if (scan.isUnavailable) {
            activateLockout(now, settings.rapidLockoutCooldownMs, "QUEDAS BANEADO / NO DISPONIBLE")
            return
        }

        if (scan.isConfirmServiceScreen) {
            // Nunca tocar "3", "5", "7" ni "RECHAZAR SERVICIO": el conductor decide manualmente.
            postOpenHoldUntilMs = maxOf(postOpenHoldUntilMs, now + POST_OPEN_HOLD_MS)
            highPriorityArmedUntilMs = 0L
            updateStatusIfChanged("CONFIRM_${scan.signature}", "Confirmar Servicio detectado • Elige tiempo o rechaza")
            return
        }

        if (scan.isActiveRideScreen) {
            postOpenHoldUntilMs = maxOf(postOpenHoldUntilMs, now + POST_OPEN_HOLD_MS)
            highPriorityArmedUntilMs = 0L
            updateStatusIfChanged("ACTIVE_RIDE", "Servicio en curso • Detección pausada")
            return
        }

        val hasAlertText = RapidFireEngine.isTopServiceAlert(
            texts = windowTexts,
            eventPackage = eventPkg,
            configuredTargetPackage = settings.rapidTargetPackage,
            keywords = keywords
        )

        if (!hasAlertText) {
            if (scan.isAvailableListScreen) {
                updateStatusIfChanged("STANDBY_LIST", "Servicios Disponibles • En espera de alerta")
            }
            return
        }

        if (now < postOpenHoldUntilMs || scan.signature == lastOpenedSignature) {
            return
        }

        val openNode = scan.firstOpenActionNode
        if (openNode != null && runCatching { RapidFireEngine.tryClickNodeOrAncestor(openNode) }.getOrDefault(false)) {
            lastOpenedSignature = scan.signature
            postOpenHoldUntilMs = now + POST_OPEN_HOLD_MS
            highPriorityArmedUntilMs = 0L
            reportAsync {
                val count = BotConfig.incrementAcceptedCount()
                BotConfig.updateLastOfferSummary("Alerta de servicio abierta (#$count) • Esperando Confirmar Servicio")
            }
        } else {
            updateStatusIfChanged("ALERT_${scan.signature}", "SERVICIO DISPONIBLE detectado en pantalla")
        }
    }

    private fun isRejectionClickEvent(event: AccessibilityEvent): Boolean {
        for (item in event.text) {
            if (RapidFireEngine.isRejectActionText(item?.toString())) return true
        }
        if (RapidFireEngine.isRejectActionText(event.contentDescription?.toString())) return true
        val source = event.source ?: return false
        return nodeOrChildrenContainReject(source, depth = 0)
    }

    private fun nodeOrChildrenContainReject(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 3) return false
        if (RapidFireEngine.isRejectActionText(node.text?.toString()) ||
            RapidFireEngine.isRejectActionText(node.contentDescription?.toString())
        ) {
            return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (nodeOrChildrenContainReject(child, depth + 1)) return true
        }
        return false
    }

    private fun activateLockout(now: Long, lockoutMs: Long, reason: String) {
        val safeLockout = lockoutMs.coerceAtLeast(BotConfig.DEFAULT_RAPID_LOCKOUT_MS)
        unavailableLockUntilMs = now + safeLockout
        highPriorityArmedUntilMs = 0L
        postOpenHoldUntilMs = 0L
        lastAlertFingerprint = null
        lastOpenedSignature = null
        val seconds = (safeLockout / 1000L).coerceAtLeast(1L)
        lastObservedStatusTag = "LOCKOUT_$now"
        reportAsync {
            BotConfig.updateLastOfferSummary("$reason • Pausa automática ${seconds}s")
            Log.w(TAG, "$reason. Pausa automática ${safeLockout}ms")
        }
    }

    private fun updateStatusIfChanged(tag: String, summary: String) {
        if (lastObservedStatusTag == tag) return
        lastObservedStatusTag = tag
        reportAsync {
            BotConfig.updateLastOfferSummary(summary)
        }
    }

    private fun extractNotificationTexts(event: AccessibilityEvent): List<String> {
        val out = mutableListOf<String>()
        for (item in event.text) {
            item?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        }
        val notification = event.parcelableData as? Notification
        val extras = notification?.extras
        if (extras != null) {
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        }
        return out
    }

    private inline fun reportAsync(crossinline block: () -> Unit) {
        serviceScope.launch { block() }
    }

    override fun onInterrupt() {
        resetActiveModuleRuntimeState()
        Log.w(TAG, "InDriverAccessibilityService interrumpido")
    }

    override fun onDestroy() {
        serviceActive = false
        activeInstance = null
        BotConfig.setAccessibilityConnected(false)
        resetActiveModuleRuntimeState()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "InDriverA11yService"
        private const val ALERT_ARM_WINDOW_MS = 3500L
        private const val POST_OPEN_HOLD_MS = 2500L
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

        @Volatile
        private var activeInstance: WeakReference<InDriverAccessibilityService>? = null

        fun isConnected(): Boolean = activeInstance?.get()?.serviceActive == true

        fun onActiveProfileChanged(@Suppress("UNUSED_PARAMETER") newProfileId: String) {
            activeInstance?.get()?.resetActiveModuleRuntimeState()
        }

        fun onBotEnabledChanged(enabled: Boolean) {
            if (!enabled) {
                activeInstance?.get()?.resetActiveModuleRuntimeState()
            }
        }
    }
}
