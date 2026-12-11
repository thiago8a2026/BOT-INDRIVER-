package com.indriverradar.bot

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * Servicio de accesibilidad exclusivo para P1000:
 * - Reacción inmediata al aparecer aviso/solicitud o coordenada calibrada (X, Y),
 *   evaluando filtros de rango configurados y respetando retraso mín/máx.
 * - Freno inmediato y enfriamiento tras aceptar/tomar el servicio y bloqueo tras NO DISPONIBLE.
 */
class InDriverAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var serviceActive = false

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private var activeManualToast: Toast? = null

    // Estado para modo P1000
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

    @Volatile
    private var lastActiveProfileIdObserved: String? = null

    private var rapidDelayJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceActive = true
        activeInstance = WeakReference(this)
        BotConfig.init(this)
        OverlayPointerConfig.init(this)
        LicenseSessionGuard.ensureStarted(this)
        LicenseSessionGuard.revalidateAsync(this)
        Log.i(TAG, "InDriverAccessibilityService conectado")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        serviceActive = false
        activeInstance = null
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
        val activeId = BotConfig.PROFILE_RAPID_FIRE
        if (lastActiveProfileIdObserved != null && lastActiveProfileIdObserved != activeId) {
            resetActiveModuleRuntimeState()
        }
        lastActiveProfileIdObserved = activeId

        if (!settings.botEnabled) return

        handleRapidFireEvent(event, settings.effectiveRapidSettings(activeId))
    }

    private fun resetActiveModuleRuntimeState() {
        rapidDelayJob?.cancel()
        rapidDelayJob = null
        rapidDispatchInFlight = false
        rapidDispatchStartedAtMs = 0L
        highPriorityArmedUntilMs = 0L
        postCaptureHoldUntilMs = 0L
        unavailableLockUntilMs = 0L
        lastRapidSignature = null
        lastAlertFingerprint = null
        FloatingBubbleService.setAutomationPassThrough(false)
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
            rapidDelayJob?.cancel()
            rapidDelayJob = null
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
                val delayMs = resolveRapidDelayMs(settings)
                if (delayMs > 0L) {
                    if (rapidDelayJob?.isActive == true) return
                    rapidDelayJob = serviceScope.launch {
                        delay(delayMs)
                        val latestNow = System.currentTimeMillis()
                        if (!serviceActive || !BotConfig.getSettings(this@InDriverAccessibilityService).botEnabled) return@launch
                        if (latestNow < postCaptureHoldUntilMs || RapidFireEngine.isLockoutActive(latestNow, unavailableLockUntilMs)) return@launch
                        executeRapidDirectNotifTap(tapX, tapY, durationMs, latestNow)
                    }
                } else {
                    executeRapidDirectNotifTap(tapX, tapY, durationMs, now)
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

            if (headScan.isPostCaptureReviewScreen) {
                rapidDelayJob?.cancel()
                rapidDelayJob = null
                highPriorityArmedUntilMs = 0L
                postCaptureHoldUntilMs = maxOf(postCaptureHoldUntilMs, now + POST_CAPTURE_HOLD_MS)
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

        // 3) GATILLO DIRECTO EN AVISO/SERVICIO DE LA APP OBJETIVO
        if (!RapidFireEngine.isTargetPackageMatch(settings.rapidTargetPackage, eventPkg, rootPkg)) {
            return
        }

        val wasPreArmed = now < highPriorityArmedUntilMs
        val windowTexts = mutableListOf<String>()

        val scan = runCatching {
            RapidFireEngine.scanAlertWindow(
                root = root,
                configuredViewId = settings.rapidTriggerViewId,
                keywords = keywords,
                allowGenericClickableFallback = wasPreArmed,
                collectedTextsOut = windowTexts
            )
        }.getOrNull() ?: return

        if (scan.isUnavailable) {
            activateAgileLockout(now, settings.rapidLockoutCooldownMs)
            return
        }

        if (scan.isPostCaptureReviewScreen) {
            rapidDelayJob?.cancel()
            rapidDelayJob = null
            highPriorityArmedUntilMs = 0L
            postCaptureHoldUntilMs = maxOf(postCaptureHoldUntilMs, now + POST_CAPTURE_HOLD_MS)
            lastRapidSignature = scan.signature
            return
        }

        if (now < postCaptureHoldUntilMs) return

        if (!RapidFireEngine.isCooldownElapsed(now, lastRapidShotTimestampMs, settings.rapidCooldownMs)) {
            return
        }
        if (scan.signature == lastRapidSignature) return

        if (settings.rapidEnableOptionalFilters &&
            !RapidFireEngine.passesOptionalFilters(windowTexts, settings)
        ) {
            lastRapidSignature = scan.signature
            return
        }

        val hasAlertText = RapidFireEngine.isTopServiceAlert(
            texts = windowTexts,
            eventPackage = eventPkg,
            configuredTargetPackage = settings.rapidTargetPackage,
            keywords = keywords
        )
        val allowCoord = settings.rapidDirectCoordinateMode &&
            (wasPreArmed || hasAlertText || scan.firstUsefulNode != null || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)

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
        val delayMs = resolveRapidDelayMs(settings)
        if (delayMs > 0L) {
            if (rapidDelayJob?.isActive == true) return
            rapidDelayJob = serviceScope.launch {
                delay(delayMs)
                val latestNow = System.currentTimeMillis()
                if (!serviceActive || !BotConfig.getSettings(this@InDriverAccessibilityService).botEnabled) return@launch
                if (latestNow < postCaptureHoldUntilMs || RapidFireEngine.isLockoutActive(latestNow, unavailableLockUntilMs)) return@launch
                executeRapidActionNow(settings, targetNode, durationMs, latestNow, signature, allowCoordinateTap, sourceLabel)
            }
            return
        }
        executeRapidActionNow(settings, targetNode, durationMs, now, signature, allowCoordinateTap, sourceLabel)
    }

    private fun resolveRapidDelayMs(settings: BotSettings): Long {
        val min = settings.minDelayMs.coerceAtLeast(0L)
        val max = settings.maxDelayMs.coerceAtLeast(min)
        if (max <= 0L) return 0L
        return if (min == max) min else kotlin.random.Random.nextLong(min, max + 1L)
    }

    private fun executeRapidDirectNotifTap(tapX: Float, tapY: Float, durationMs: Long, now: Long) {
        if (now < postCaptureHoldUntilMs || rapidDispatchInFlight) return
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
                postCaptureHoldUntilMs = maxOf(
                    postCaptureHoldUntilMs,
                    System.currentTimeMillis() + POST_CAPTURE_HOLD_MS
                )
                reportAsync {
                    val count = BotConfig.incrementAcceptedCount()
                    BotConfig.updateLastOfferSummary(
                        "DISPARO AVISO (${tapX.toInt()}, ${tapY.toInt()}) • ${durationMs}ms • Total: $count"
                    )
                }
            } else {
                highPriorityArmedUntilMs = System.currentTimeMillis() + HIGH_PRIORITY_WINDOW_MS
                postCaptureHoldUntilMs = 0L
            }
        }
        if (!dispatched) {
            rapidDispatchInFlight = false
            postCaptureHoldUntilMs = 0L
            highPriorityArmedUntilMs = now + HIGH_PRIORITY_WINDOW_MS
        }
    }

    private fun executeRapidActionNow(
        settings: BotSettings,
        targetNode: AccessibilityNodeInfo?,
        durationMs: Long,
        now: Long,
        signature: String,
        allowCoordinateTap: Boolean,
        sourceLabel: String,
    ) {
        if (now < postCaptureHoldUntilMs || rapidDispatchInFlight) return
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
                    postCaptureHoldUntilMs = maxOf(
                        postCaptureHoldUntilMs,
                        System.currentTimeMillis() + POST_CAPTURE_HOLD_MS
                    )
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
            rapidDelayJob?.cancel()
            rapidDelayJob = null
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
                postCaptureHoldUntilMs = maxOf(
                    postCaptureHoldUntilMs,
                    System.currentTimeMillis() + POST_CAPTURE_HOLD_MS
                )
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
                postCaptureHoldUntilMs = maxOf(
                    postCaptureHoldUntilMs,
                    System.currentTimeMillis() + POST_CAPTURE_HOLD_MS
                )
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
        rapidDelayJob?.cancel()
        rapidDelayJob = null
        unavailableLockUntilMs = now + safeLockout
        highPriorityArmedUntilMs = 0L
        postCaptureHoldUntilMs = 0L
        lastRapidSignature = null
        lastAlertFingerprint = null
        reportAsync {
            BotConfig.updateLastOfferSummary("NO DISPONIBLE • Bloqueo ${safeLockout}ms")
            Log.w(TAG, "Estado NO DISPONIBLE detectado. Bloqueo ${safeLockout}ms")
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

    private fun showQuickManualToast(text: String) {
        mainHandler.post {
            activeManualToast?.cancel()
            activeManualToast = Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).also {
                it.show()
            }
        }
    }

    private fun dispatchManualHorizontalSwipe(
        yPx: Float,
        leftToRight: Boolean,
        onResult: (Boolean) -> Unit,
    ): Boolean {
        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(720)
        val screenHeight = dm.heightPixels.coerceAtLeast(1280)
        val settings = BotConfig.getSettings(this)

        val resolvedY = when {
            yPx.isFinite() && yPx > 0f -> yPx
            settings.swipePointerY > 0 -> settings.swipePointerY.toFloat()
            else -> screenHeight * DEFAULT_MANUAL_SWIPE_Y_RATIO
        }.coerceIn(screenHeight * 0.12f, screenHeight * 0.96f)

        val rightX = (screenWidth * 0.88f).coerceAtLeast(120f)
        val leftX = (screenWidth * 0.12f).coerceAtLeast(24f)
        val startX = if (leftToRight) leftX else rightX
        val endX = if (leftToRight) rightX else leftX
        val dirBadge = if (leftToRight) "→" else "←"

        inDriverStabilizeUntilMsCheck()
        return RapidFireEngine.dispatchSwipeGesture(
            service = this,
            startX = startX,
            startY = resolvedY,
            endX = endX,
            endY = resolvedY,
            durationMs = MANUAL_SWIPE_DURATION_MS
        ) { ok ->
            if (ok) {
                val msg = "SWIPE_PUNTERO_OK ($dirBadge Y=${resolvedY.roundToInt()})"
                Log.i(TAG, "$msg (${startX.roundToInt()} -> ${endX.roundToInt()})")
                showQuickManualToast("SWIPE_PUNTERO_OK $dirBadge")
                reportAsync { BotConfig.updateLastOfferSummary(msg) }
            } else {
                Log.w(TAG, "SWIPE_PUNTERO_FAIL | Y=${resolvedY.roundToInt()}")
                showQuickManualToast("SWIPE_PUNTERO_FAIL")
            }
            mainHandler.post { onResult(ok) }
        }
    }

    private fun inDriverStabilizeUntilMsCheck() {
        postCaptureHoldUntilMs = maxOf(
            postCaptureHoldUntilMs,
            System.currentTimeMillis() + MANUAL_SWIPE_DURATION_MS + 120L
        )
    }

    private fun dispatchManualVerticalSwipe(
        xPx: Float,
        yPx: Float,
        topToBottom: Boolean,
        onResult: (Boolean) -> Unit,
    ): Boolean {
        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(720)
        val screenHeight = dm.heightPixels.coerceAtLeast(1280)

        val resolvedX = (if (xPx.isFinite() && xPx > 0f) xPx else screenWidth * 0.50f)
            .coerceIn(screenWidth * 0.08f, screenWidth * 0.92f)
        val minY = screenHeight * 0.16f
        val maxY = screenHeight * 0.88f
        val halfSpan = screenHeight * 0.22f
        val centerY = (if (yPx.isFinite() && yPx > 0f) yPx else screenHeight * 0.54f)
            .coerceIn(minY + halfSpan * 0.65f, maxY - halfSpan * 0.65f)
        val upperY = (centerY - halfSpan).coerceAtLeast(minY)
        val lowerY = (centerY + halfSpan).coerceAtMost(maxY)

        val startY = if (topToBottom) upperY else lowerY
        val endY = if (topToBottom) lowerY else upperY
        val dirBadge = if (topToBottom) "↓" else "↑"

        inDriverStabilizeUntilMsCheck()

        return RapidFireEngine.dispatchSwipeGesture(
            service = this,
            startX = resolvedX,
            startY = startY,
            endX = resolvedX,
            endY = endY,
            durationMs = MANUAL_SWIPE_DURATION_MS
        ) { ok ->
            if (ok) {
                val msg = "SWIPE_VERTICAL_OK ($dirBadge X=${resolvedX.roundToInt()})"
                Log.i(TAG, "$msg (${startY.roundToInt()} -> ${endY.roundToInt()})")
                showQuickManualToast("SWIPE_Y_OK $dirBadge")
                reportAsync { BotConfig.updateLastOfferSummary(msg) }
            } else {
                Log.w(TAG, "SWIPE_VERTICAL_FAIL | X=${resolvedX.roundToInt()}")
                showQuickManualToast("SWIPE_Y_FAIL")
            }
            mainHandler.post { onResult(ok) }
        }
    }

    private fun dispatchManualTapInRect(
        rect: Rect,
        preferX: Float,
        preferY: Float,
        profileLabel: String,
        onResult: (Boolean) -> Unit,
    ): Boolean {
        val pointerBounds = OverlayPointerBounds(rect.left, rect.top, rect.right, rect.bottom)
        val targetCoords = pointerBounds.clampPoint(preferX, preferY)
        return dispatchManualTap(targetCoords.first, targetCoords.second, profileLabel, onResult)
    }

    private fun dispatchManualTap(
        xPx: Float,
        yPx: Float,
        profileLabel: String,
        onResult: (Boolean) -> Unit,
    ): Boolean {
        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(720)
        val screenHeight = dm.heightPixels.coerceAtLeast(1280)
        val safeX = xPx.coerceIn(1f, screenWidth.toFloat() - 1f)
        val safeY = yPx.coerceIn(1f, screenHeight.toFloat() - 1f)
        val durationMs = BotConfig.getSettings(this).rapidGestureDurationMs.coerceIn(
            BotConfig.MIN_RAPID_GESTURE_DURATION_MS,
            BotConfig.MAX_RAPID_GESTURE_DURATION_MS
        )

        return RapidFireEngine.dispatchUltraFastTap(
            service = this,
            x = safeX,
            y = safeY,
            durationMs = durationMs
        ) { ok ->
            if (ok) {
                val msg = "TAP_PUNTERO_OK ($profileLabel • ${safeX.roundToInt()},${safeY.roundToInt()})"
                Log.i(TAG, msg)
                showQuickManualToast("TAP_OK ($profileLabel)")
                reportAsync { BotConfig.updateLastOfferSummary(msg) }
            } else {
                Log.w(TAG, "TAP_PUNTERO_FAIL ($profileLabel)")
                showQuickManualToast("TAP_FAIL")
            }
            mainHandler.post { onResult(ok) }
        }
    }

    override fun onInterrupt() {
        resetActiveModuleRuntimeState()
        Log.w(TAG, "InDriverAccessibilityService interrumpido")
    }

    override fun onDestroy() {
        serviceActive = false
        activeInstance = null
        resetActiveModuleRuntimeState()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "InDriverA11yService"
        private const val MANUAL_SWIPE_DURATION_MS = 300L
        private const val DEFAULT_MANUAL_SWIPE_Y_RATIO = 0.84f
        private const val HIGH_PRIORITY_WINDOW_MS = 4000L
        private const val POST_CAPTURE_HOLD_MS = 2500L
        private const val DISPATCH_IN_FLIGHT_TIMEOUT_MS = 180L
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

        @Volatile
        private var activeInstance: WeakReference<InDriverAccessibilityService>? = null

        fun isConnected(): Boolean = activeInstance?.get()?.serviceActive == true

        fun onActiveProfileChanged(newProfileId: String) {
            activeInstance?.get()?.let { svc ->
                svc.lastActiveProfileIdObserved = newProfileId
                svc.resetActiveModuleRuntimeState()
            }
        }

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

        fun triggerManualQuickOfferSwipe(
            yPx: Float = 0f,
            onResult: (Boolean) -> Unit = {},
        ): Boolean = triggerManualHorizontalSwipe(yPx = yPx, leftToRight = false, onResult = onResult)

        fun triggerManualHorizontalSwipe(
            yPx: Float = 0f,
            leftToRight: Boolean = false,
            onResult: (Boolean) -> Unit = {},
        ): Boolean {
            val service = activeInstance?.get() ?: return false
            if (!service.serviceActive) return false
            if (!LicenseSessionGuard.isOperationAuthorized()) return false
            return service.dispatchManualHorizontalSwipe(yPx, leftToRight, onResult)
        }

        fun triggerManualVerticalSwipe(
            xPx: Float = 0f,
            yPx: Float = 0f,
            topToBottom: Boolean = false,
            onResult: (Boolean) -> Unit = {},
        ): Boolean {
            val service = activeInstance?.get() ?: return false
            if (!service.serviceActive) return false
            if (!LicenseSessionGuard.isOperationAuthorized()) return false
            return service.dispatchManualVerticalSwipe(xPx, yPx, topToBottom, onResult)
        }

        fun triggerManualTap(
            xPx: Float,
            yPx: Float,
            profileLabel: String,
            onResult: (Boolean) -> Unit = {},
        ): Boolean {
            val service = activeInstance?.get() ?: return false
            if (!service.serviceActive) return false
            if (!LicenseSessionGuard.isOperationAuthorized()) return false
            return service.dispatchManualTap(xPx, yPx, profileLabel, onResult)
        }

        fun triggerManualTapInRect(
            rect: Rect,
            preferX: Float,
            preferY: Float,
            profileLabel: String,
            onResult: (Boolean) -> Unit = {},
        ): Boolean {
            val service = activeInstance?.get() ?: return false
            if (!service.serviceActive) return false
            if (!LicenseSessionGuard.isOperationAuthorized()) return false
            return service.dispatchManualTapInRect(rect, preferX, preferY, profileLabel, onResult)
        }
    }
}
