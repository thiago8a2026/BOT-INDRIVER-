package com.indriverradar.bot

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Servicio de accesibilidad para automatización de ultra baja latencia:
 * - Perfil inDriver: evalúa tarjetas visibles y pulsa Aceptar según rangos configurados.
 * - Perfil Disparo Rápido: gatillo inmediato por aviso superior / alerta inicial en milisegundos,
 *   sin lógica de 3/5/7 min ni persecución de pantallas posteriores tras tomar el servicio.
 */
class InDriverAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pendingClickJob: Job? = null

    @Volatile
    private var serviceActive = false

    @Volatile
    private var lastOfferSignature: String? = null

    @Volatile
    private var lastProcessedTimestampMs: Long = 0L

    @Volatile
    private var lastReadTimestampMs: Long = 0L

    @Volatile
    private var lastScreenHash: Int = 0

    @Volatile
    private var lastRapidShotTimestampMs: Long = 0L

    @Volatile
    private var lastRapidSignature: String? = null

    @Volatile
    private var lastAlertFingerprint: String? = null

    @Volatile
    private var rapidDispatchInFlight: Boolean = false

    @Volatile
    private var rapidDispatchStartedAtMs: Long = 0L

    @Volatile
    private var highPriorityArmedUntilMs: Long = 0L

    @Volatile
    private var postCaptureHoldUntilMs: Long = 0L

    @Volatile
    private var unavailableLockUntilMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceActive = true
        activeInstance = WeakReference(this)
        BotConfig.init(this)
        LicenseSessionGuard.ensureStarted(this)
        Log.i(TAG, "InDriverAccessibilityService conectado")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        serviceActive = false
        activeInstance = null
        pendingClickJob?.cancel()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !serviceActive) return

        LicenseSessionGuard.ensureStarted(this)
        if (!LicenseSessionGuard.isOperationAuthorized()) {
            pendingClickJob?.cancel()
            BotConfig.setBotEnabled(this, false)
            return
        }

        val settings = BotConfig.getSettings(this)
        if (!settings.botEnabled) return

        when (settings.activeProfile) {
            BotProfile.INDRIVER -> {
                val type = event.eventType
                if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                ) {
                    handleInDriverEvent(event, settings)
                }
            }
            BotProfile.RAPID_FIRE -> handleRapidFireEvent(event, settings)
        }
    }

    private fun handleInDriverEvent(event: AccessibilityEvent, settings: BotSettings) {
        if (settings.maxPickupMeters < 0 ||
            settings.minTripMeters <= 0 ||
            settings.maxTripMeters < settings.minTripMeters ||
            settings.maxRatePerKm < settings.minRatePerKm ||
            settings.maxDelayMs < settings.minDelayMs
        ) {
            return
        }

        val now = System.currentTimeMillis()
        if ((now - lastReadTimestampMs) < READ_COOLDOWN_MS) return

        val root = rootInActiveWindow ?: return
        val activePackage = (event.packageName ?: root.packageName)?.toString() ?: return
        if (activePackage !in TARGET_PACKAGES) return

        lastReadTimestampMs = now

        val collectedTexts = mutableListOf<String>()
        runCatching { collectNodeTexts(root, collectedTexts) }
        if (collectedTexts.isEmpty()) return

        val screenHash = collectedTexts.hashCode()
        if (screenHash == lastScreenHash &&
            (now - lastProcessedTimestampMs) < SAME_SCREEN_COOLDOWN_MS
        ) {
            return
        }
        lastScreenHash = screenHash

        val parsedOffer = OfferParser.parseFromTexts(collectedTexts) ?: return

        if (parsedOffer.signature == lastOfferSignature &&
            (now - lastProcessedTimestampMs) < DUPLICATE_COOLDOWN_MS
        ) {
            return
        }

        val evaluation = OfferParser.evaluate(parsedOffer, settings)
        BotConfig.updateLastOfferSummary(
            "${parsedOffer.pickupMeters}m / ${parsedOffer.tripMeters}m • " +
                "$${parsedOffer.fare.roundToInt()} ($${parsedOffer.ratePerKm.roundToInt()}/km) -> ${evaluation.reason}"
        )

        if (!evaluation.matches) {
            lastOfferSignature = parsedOffer.signature
            lastProcessedTimestampMs = now
            Log.d(TAG, "Oferta descartada: ${evaluation.reason}")
            return
        }

        lastOfferSignature = parsedOffer.signature
        lastProcessedTimestampMs = now

        val minDelay = settings.minDelayMs.coerceAtLeast(0L)
        val maxDelay = settings.maxDelayMs.coerceAtLeast(minDelay)
        val humanDelayMs = if (maxDelay > minDelay) {
            Random.nextLong(minDelay, maxDelay + 1L)
        } else {
            minDelay
        }

        pendingClickJob?.cancel()
        pendingClickJob = serviceScope.launch {
            delay(humanDelayMs)

            val latest = BotConfig.getSettings(this@InDriverAccessibilityService)
            if (!latest.botEnabled || latest.activeProfile != BotProfile.INDRIVER) {
                return@launch
            }

            withContext(Dispatchers.Main.immediate) {
                val freshRoot = rootInActiveWindow ?: return@withContext
                val pkg = freshRoot.packageName?.toString()
                if (pkg !in TARGET_PACKAGES) return@withContext

                val clicked = findAndClickAcceptButton(freshRoot)
                if (clicked) {
                    val count = BotConfig.incrementAcceptedCount()
                    Log.i(TAG, "Oferta aceptada tras ${humanDelayMs}ms. Total sesión: $count")
                } else {
                    Log.w(TAG, "Oferta válida pero no se encontró botón clickable 'Aceptar/Accept'")
                }
            }
        }
    }

    private fun handleRapidFireEvent(event: AccessibilityEvent, settings: BotSettings) {
        val type = event.eventType
        val now = System.currentTimeMillis()
        val keywords = RapidFireEngine.parseTriggerKeywords(settings.rapidTriggerText)
        val durationMs = settings.rapidGestureDurationMs.coerceIn(
            BotConfig.MIN_RAPID_GESTURE_DURATION_MS,
            BotConfig.MAX_RAPID_GESTURE_DURATION_MS
        )

        // 1) GATILLO POR NOTIFICACIÓN SUPERIOR (barra superior)
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val notifTexts = extractNotificationTexts(event)
            if (notifTexts.isEmpty()) return

            if (RapidFireEngine.containsUnavailableState(notifTexts)) {
                activateAgileLockout(now, settings.rapidLockoutCooldownMs)
                return
            }

            val eventPkg = event.packageName?.toString()
            if (!RapidFireEngine.isTopServiceAlert(notifTexts, eventPkg, settings.rapidTargetPackage, keywords)) {
                return
            }
            if (settings.rapidEnableOptionalFilters &&
                !RapidFireEngine.passesOptionalFilters(notifTexts, settings)
            ) {
                return
            }

            val alertFingerprint = notifTexts.joinToString("|").hashCode().toString()
            if (alertFingerprint == lastAlertFingerprint && now < postCaptureHoldUntilMs) {
                return
            }

            // Nuevo aviso superior válido: limpia retención anterior y arma captura inmediata
            postCaptureHoldUntilMs = 0L
            lastRapidSignature = null
            lastAlertFingerprint = alertFingerprint
            highPriorityArmedUntilMs = now + HIGH_PRIORITY_WINDOW_MS

            if (RapidFireEngine.isLockoutActive(now, unavailableLockUntilMs)) return
            if (!RapidFireEngine.isCooldownElapsed(now, lastRapidShotTimestampMs, settings.rapidCooldownMs)) {
                return
            }

            if (settings.rapidDirectCoordinateMode && settings.rapidTapX > 0 && settings.rapidTapY > 0) {
                if (rapidDispatchInFlight && (now - rapidDispatchStartedAtMs) < DISPATCH_IN_FLIGHT_TIMEOUT_MS) {
                    return
                }
                val tapX = settings.rapidTapX.toFloat()
                val tapY = settings.rapidTapY.toFloat()
                rapidDispatchInFlight = true
                rapidDispatchStartedAtMs = now
                lastRapidShotTimestampMs = now
                postCaptureHoldUntilMs = now + POST_CAPTURE_HOLD_MS
                highPriorityArmedUntilMs = 0L

                val dispatched = RapidFireEngine.dispatchUltraFastTap(
                    service = this,
                    x = tapX,
                    y = tapY,
                    durationMs = durationMs
                ) { ok ->
                    rapidDispatchInFlight = false
                    if (ok) {
                        reportAsync {
                            val count = BotConfig.incrementAcceptedCount()
                            BotConfig.updateLastOfferSummary(
                                "DISPARO AVISO (${tapX.toInt()}, ${tapY.toInt()}) • ${durationMs}ms • Total: $count"
                            )
                        }
                    } else {
                        // Si el gesto fue cancelado, re-arma brevemente para capturar el banner/alerta visual
                        highPriorityArmedUntilMs = System.currentTimeMillis() + HIGH_PRIORITY_WINDOW_MS
                        postCaptureHoldUntilMs = 0L
                    }
                }
                if (!dispatched) {
                    rapidDispatchInFlight = false
                    postCaptureHoldUntilMs = 0L
                    highPriorityArmedUntilMs = now + HIGH_PRIORITY_WINDOW_MS
                }
            } else {
                reportAsync {
                    BotConfig.updateLastOfferSummary("Aviso superior ARMADO: esperando botón útil")
                }
            }
            return
        }

        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }

        if (rapidDispatchInFlight && (now - rapidDispatchStartedAtMs) < DISPATCH_IN_FLIGHT_TIMEOUT_MS) {
            return
        }
        rapidDispatchInFlight = false

        if (RapidFireEngine.isLockoutActive(now, unavailableLockUntilMs)) return

        val eventPkg = event.packageName?.toString()
        val root = rootInActiveWindow ?: return
        val rootPkg = root.packageName?.toString()

        // 2) GATILLO POR BANNER HEADS-UP EN SYSTEMUI
        if (eventPkg == SYSTEM_UI_PACKAGE && rootPkg == SYSTEM_UI_PACKAGE) {
            val headTexts = mutableListOf<String>()
            val headScan = runCatching {
                RapidFireEngine.scanAlertWindow(
                    root = root,
                    configuredViewId = settings.rapidTriggerViewId,
                    keywords = keywords,
                    allowGenericClickableFallback = true,
                    collectedTextsOut = headTexts
                )
            }.getOrNull() ?: return

            if (headScan.isUnavailable) {
                activateAgileLockout(now, settings.rapidLockoutCooldownMs)
                return
            }

            val wasPreArmed = now < highPriorityArmedUntilMs
            val isAlert = RapidFireEngine.isTopServiceAlert(
                texts = headTexts,
                eventPackage = eventPkg,
                configuredTargetPackage = settings.rapidTargetPackage,
                keywords = keywords
            )
            if (!isAlert && !wasPreArmed) return
            if (now < postCaptureHoldUntilMs) return

            if (settings.rapidEnableOptionalFilters &&
                !RapidFireEngine.passesOptionalFilters(headTexts, settings)
            ) {
                return
            }

            val fingerprint = headTexts.joinToString("|").hashCode().toString()
            if (fingerprint == lastAlertFingerprint && headScan.signature == lastRapidSignature) {
                return
            }
            if (!RapidFireEngine.isCooldownElapsed(now, lastRapidShotTimestampMs, settings.rapidCooldownMs)) {
                return
            }

            lastAlertFingerprint = fingerprint
            dispatchRapidAction(
                settings = settings,
                targetNode = headScan.firstUsefulNode,
                durationMs = durationMs,
                now = now,
                signature = headScan.signature,
                allowCoordinateTap = settings.rapidDirectCoordinateMode,
                sourceLabel = "HEADS-UP"
            )
            return
        }

        // 3) GATILLO EN ALERTA INICIAL DE LA APP OBJETIVO (sin perseguir pantallas posteriores)
        if (!RapidFireEngine.isTargetPackageMatch(settings.rapidTargetPackage, eventPkg, rootPkg)) {
            return
        }

        val wasPreArmed = now < highPriorityArmedUntilMs
        val optionalTexts = if (settings.rapidEnableOptionalFilters) mutableListOf<String>() else null

        val scan = runCatching {
            RapidFireEngine.scanAlertWindow(
                root = root,
                configuredViewId = settings.rapidTriggerViewId,
                keywords = keywords,
                allowGenericClickableFallback = wasPreArmed,
                collectedTextsOut = optionalTexts
            )
        }.getOrNull() ?: return

        if (scan.isUnavailable) {
            activateAgileLockout(now, settings.rapidLockoutCooldownMs)
            return
        }

        // Vista posterior de revisión manual ("Confirmar Servicio"): NUNCA perseguir ni disparar aquí
        if (scan.isPostCaptureReviewScreen) {
            highPriorityArmedUntilMs = 0L
            return
        }

        // Una vez tomado el servicio en este ciclo, no perseguir pantallas posteriores
        if (now < postCaptureHoldUntilMs) return

        if (!RapidFireEngine.isCooldownElapsed(now, lastRapidShotTimestampMs, settings.rapidCooldownMs)) {
            return
        }
        if (scan.signature == lastRapidSignature) return

        if (optionalTexts != null && !RapidFireEngine.passesOptionalFilters(optionalTexts, settings)) {
            lastRapidSignature = scan.signature
            return
        }

        val allowCoord = settings.rapidDirectCoordinateMode &&
            (wasPreArmed || scan.firstUsefulNode != null || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)

        dispatchRapidAction(
            settings = settings,
            targetNode = scan.firstUsefulNode,
            durationMs = durationMs,
            now = now,
            signature = scan.signature,
            allowCoordinateTap = allowCoord,
            sourceLabel = if (wasPreArmed) "AVISO" else "ALERTA"
        )
    }

    private fun dispatchRapidAction(
        settings: BotSettings,
        targetNode: AccessibilityNodeInfo?,
        durationMs: Long,
        now: Long,
        signature: String,
        allowCoordinateTap: Boolean,
        sourceLabel: String,
    ) {
        if (allowCoordinateTap && settings.rapidTapX > 0 && settings.rapidTapY > 0) {
            val tapX = settings.rapidTapX.toFloat()
            val tapY = settings.rapidTapY.toFloat()

            rapidDispatchInFlight = true
            rapidDispatchStartedAtMs = now
            lastRapidShotTimestampMs = now
            lastRapidSignature = signature
            highPriorityArmedUntilMs = 0L
            postCaptureHoldUntilMs = now + POST_CAPTURE_HOLD_MS

            val dispatched = RapidFireEngine.dispatchUltraFastTap(
                service = this,
                x = tapX,
                y = tapY,
                durationMs = durationMs
            ) { ok ->
                rapidDispatchInFlight = false
                if (ok) {
                    reportAsync {
                        val count = BotConfig.incrementAcceptedCount()
                        BotConfig.updateLastOfferSummary(
                            "$sourceLabel (${tapX.toInt()}, ${tapY.toInt()}) • ${durationMs}ms • Total: $count"
                        )
                    }
                } else if (targetNode != null) {
                    tryClickNodeOrBoundsFallback(targetNode, durationMs, sourceLabel)
                } else {
                    postCaptureHoldUntilMs = 0L
                }
            }
            if (dispatched) return

            rapidDispatchInFlight = false
            postCaptureHoldUntilMs = 0L
        }

        val node = targetNode ?: return
        rapidDispatchInFlight = true
        rapidDispatchStartedAtMs = now
        lastRapidShotTimestampMs = now
        lastRapidSignature = signature
        highPriorityArmedUntilMs = 0L
        postCaptureHoldUntilMs = now + POST_CAPTURE_HOLD_MS

        val clicked = runCatching { RapidFireEngine.tryClickNodeOrAncestor(node) }.getOrDefault(false)
        if (clicked) {
            rapidDispatchInFlight = false
            val label = node.text?.toString()?.trim()?.take(22)?.takeIf { it.isNotEmpty() } ?: "Botón"
            reportAsync {
                val count = BotConfig.incrementAcceptedCount()
                BotConfig.updateLastOfferSummary("$sourceLabel ($label) • Total: $count")
                Log.i(TAG, "Servicio capturado por nodo ($label). Total: $count")
            }
            return
        }

        val coords = RapidFireEngine.resolveNodeCenterOrFallback(
            node = node,
            fallbackX = settings.rapidTapX,
            fallbackY = settings.rapidTapY
        )
        if (coords == null) {
            rapidDispatchInFlight = false
            postCaptureHoldUntilMs = 0L
            return
        }

        val dispatched = RapidFireEngine.dispatchUltraFastTap(
            service = this,
            x = coords.first,
            y = coords.second,
            durationMs = durationMs
        ) { ok ->
            rapidDispatchInFlight = false
            if (ok) {
                reportAsync {
                    val count = BotConfig.incrementAcceptedCount()
                    BotConfig.updateLastOfferSummary(
                        "$sourceLabel (${coords.first.toInt()}, ${coords.second.toInt()}) • ${durationMs}ms • Total: $count"
                    )
                }
            } else {
                postCaptureHoldUntilMs = 0L
            }
        }
        if (!dispatched) {
            rapidDispatchInFlight = false
            postCaptureHoldUntilMs = 0L
        }
    }

    private fun tryClickNodeOrBoundsFallback(
        node: AccessibilityNodeInfo,
        durationMs: Long,
        sourceLabel: String,
    ) {
        val clicked = runCatching { RapidFireEngine.tryClickNodeOrAncestor(node) }.getOrDefault(false)
        if (clicked) {
            reportAsync {
                val count = BotConfig.incrementAcceptedCount()
                BotConfig.updateLastOfferSummary("$sourceLabel Fallback Nodo • Total: $count")
            }
            return
        }
        val bounds = RapidFireEngine.resolveNodeCenterOrFallback(node, fallbackX = 0, fallbackY = 0) ?: run {
            postCaptureHoldUntilMs = 0L
            return
        }
        RapidFireEngine.dispatchUltraFastTap(this, bounds.first, bounds.second, durationMs) { ok ->
            if (ok) {
                reportAsync {
                    val count = BotConfig.incrementAcceptedCount()
                    BotConfig.updateLastOfferSummary("$sourceLabel Fallback Gesto • Total: $count")
                }
            } else {
                postCaptureHoldUntilMs = 0L
            }
        }
    }

    private fun activateAgileLockout(now: Long, lockoutMs: Long) {
        val safeLockout = lockoutMs.coerceAtLeast(BotConfig.MIN_RAPID_LOCKOUT_MS)
        unavailableLockUntilMs = now + safeLockout
        highPriorityArmedUntilMs = 0L
        postCaptureHoldUntilMs = 0L
        lastRapidSignature = null
        lastAlertFingerprint = null
        reportAsync {
            BotConfig.updateLastOfferSummary("NO DISPONIBLE • Pausa ágil ${safeLockout}ms")
            Log.w(TAG, "Estado NO DISPONIBLE detectado. Bloqueo ágil ${safeLockout}ms")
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
        pendingClickJob?.cancel()
        Log.w(TAG, "InDriverAccessibilityService interrumpido")
    }

    override fun onDestroy() {
        serviceActive = false
        activeInstance = null
        pendingClickJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun collectNodeTexts(node: AccessibilityNodeInfo, out: MutableList<String>) {
        if (out.size >= MAX_COLLECTED_NODES) return

        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { desc ->
            if (out.lastOrNull() != desc) out.add(desc)
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectNodeTexts(child, out)
        }
    }

    private fun findAndClickAcceptButton(node: AccessibilityNodeInfo): Boolean {
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val matchesLabel = ACCEPT_KEYWORDS.any { kw ->
            text.contains(kw, ignoreCase = true) || desc.contains(kw, ignoreCase = true)
        }

        if (matchesLabel) {
            var target: AccessibilityNodeInfo? = node
            var depth = 0
            while (target != null && depth < 4) {
                if (target.isClickable && target.isEnabled) {
                    return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                target = target.parent
                depth++
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findAndClickAcceptButton(child)) return true
        }
        return false
    }

    companion object {
        private const val TAG = "InDriverA11yService"
        private const val MAX_COLLECTED_NODES = 60
        private const val READ_COOLDOWN_MS = 80L
        private const val SAME_SCREEN_COOLDOWN_MS = 120L
        private const val DUPLICATE_COOLDOWN_MS = 2500L
        private const val HIGH_PRIORITY_WINDOW_MS = 4000L
        private const val POST_CAPTURE_HOLD_MS = 2500L
        private const val DISPATCH_IN_FLIGHT_TIMEOUT_MS = 180L
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

        @Volatile
        private var activeInstance: WeakReference<InDriverAccessibilityService>? = null

        fun isConnected(): Boolean = activeInstance?.get()?.serviceActive == true

        fun triggerTestTap(
            x: Int,
            y: Int,
            durationMs: Long,
            onResult: (Boolean) -> Unit = {},
        ): Boolean {
            val service = activeInstance?.get() ?: return false
            if (!service.serviceActive) return false
            if (!LicenseSessionGuard.isOperationAuthorized()) return false
            return RapidFireEngine.dispatchUltraFastTap(
                service = service,
                x = x.toFloat(),
                y = y.toFloat(),
                durationMs = durationMs.coerceIn(
                    BotConfig.MIN_RAPID_GESTURE_DURATION_MS,
                    BotConfig.MAX_RAPID_GESTURE_DURATION_MS
                ),
                onResult = onResult
            )
        }

        val TARGET_PACKAGES = setOf(
            "sinet.startup.inDriver",
        )

        private val ACCEPT_KEYWORDS = listOf("aceptar", "accept")
    }
}
