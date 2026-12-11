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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * Servicio de accesibilidad exclusivo para P1000:
 * - Al aparecer aviso/burbuja o solicitud (y cumplir recogida máxima si > 0), inicia ráfaga rápida
 *   de toques usando duración de toque y anti-rebote hasta ganar/asignar el servicio.
 * - Freno inmediato al ganar/tomar el servicio y bloqueo tras NO DISPONIBLE (30000 ms por defecto).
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
    private var activeRideTaken: Boolean = false

    @Volatile
    private var wasUnavailableLockedOut: Boolean = false

    @Volatile
    private var lastActiveRideCheckMs: Long = 0L

    @Volatile
    private var latestBurstOnConfirmScreen: Boolean = false

    @Volatile
    private var lastActiveProfileIdObserved: String? = null

    private var rapidBurstJob: Job? = null

    @Volatile
    private var latestBurstTargetNode: AccessibilityNodeInfo? = null

    @Volatile
    private var latestBurstSourceLabel: String = "ALERTA"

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
        rapidBurstJob?.cancel()
        rapidBurstJob = null
        latestBurstTargetNode = null
        latestBurstOnConfirmScreen = false
        rapidDispatchInFlight = false
        rapidDispatchStartedAtMs = 0L
        highPriorityArmedUntilMs = 0L
        postCaptureHoldUntilMs = 0L
        unavailableLockUntilMs = 0L
        activeRideTaken = false
        wasUnavailableLockedOut = false
        lastActiveRideCheckMs = 0L
        lastRapidSignature = null
        lastAlertFingerprint = null
        FloatingBubbleService.setAutomationPassThrough(false)
    }

    private fun handleRapidFireEvent(event: AccessibilityEvent, settings: BotSettings) {
        val type = event.eventType
        val now = System.currentTimeMillis()
        val keywords = RapidFireEngine.parseTriggerKeywords(settings.rapidTriggerText)

        // 1) GATILLO POR NOTIFICACIÓN / BURBUJA SUPERIOR
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val notifTexts = extractNotificationTexts(event)
            if (notifTexts.isEmpty()) return

            if (RapidFireEngine.containsUnavailableState(notifTexts)) {
                stopBurstAndActivateLockout(now, settings.rapidLockoutCooldownMs)
                return
            }

            if (notifTexts.any { RapidFireEngine.isPostCaptureText(it) }) {
                stopBurstOnRideWon(now, "SERVICIO GANADO")
                return
            }

            val eventPkg = event.packageName?.toString()
            if (!RapidFireEngine.isTopServiceAlert(notifTexts, eventPkg, settings.rapidTargetPackage, keywords)) {
                return
            }
            if (!RapidFireEngine.passesPickupFilter(notifTexts, settings)) {
                cancelActiveBurst()
                return
            }

            val alertFingerprint = notifTexts.joinToString("|").hashCode().toString()
            if (alertFingerprint == lastAlertFingerprint && now < postCaptureHoldUntilMs) {
                return
            }

            if (RapidFireEngine.isLockoutActive(now, unavailableLockUntilMs)) return

            if (activeRideTaken) {
                if (now < postCaptureHoldUntilMs) return
                val activeRoot = rootInActiveWindow
                if (activeRoot != null) {
                    val activeScan = runCatching {
                        RapidFireEngine.scanAlertWindow(
                            root = activeRoot,
                            keywords = keywords,
                            preferredArrivalMinutes = settings.rapidArrivalMinutes,
                            allowGenericClickableFallback = false
                        )
                    }.getOrNull()
                    if (activeScan?.isPostCaptureReviewScreen == true) {
                        return
                    }
                }
                activeRideTaken = false
            }

            // Nuevo aviso válido: arma captura inmediata e inicia ráfaga si está en modo coordenada
            wasUnavailableLockedOut = false
            postCaptureHoldUntilMs = 0L
            lastRapidSignature = null
            lastAlertFingerprint = alertFingerprint
            latestBurstOnConfirmScreen = false
            highPriorityArmedUntilMs = now + HIGH_PRIORITY_WINDOW_MS

            if (settings.rapidDirectCoordinateMode && settings.rapidTapX > 0 && settings.rapidTapY > 0) {
                startOrKeepBurst(settings = settings, targetNode = null, sourceLabel = "AVISO")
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

        if (RapidFireEngine.isLockoutActive(now, unavailableLockUntilMs)) {
            cancelActiveBurst()
            return
        }

        if (activeRideTaken &&
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            (now - lastActiveRideCheckMs) < ACTIVE_RIDE_SCAN_THROTTLE_MS
        ) {
            return
        }
        if (activeRideTaken) {
            lastActiveRideCheckMs = now
        }

        val eventPkg = event.packageName?.toString()
        val root = rootInActiveWindow ?: return
        val rootPkg = root.packageName?.toString()

        // 2) GATILLO POR BANNER HEADS-UP EN SYSTEMUI
        if (eventPkg == SYSTEM_UI_PACKAGE && rootPkg == SYSTEM_UI_PACKAGE) {
            if (activeRideTaken) return

            val headTexts = mutableListOf<String>()
            val headScan = runCatching {
                RapidFireEngine.scanAlertWindow(
                    root = root,
                    keywords = keywords,
                    preferredArrivalMinutes = settings.rapidArrivalMinutes,
                    allowGenericClickableFallback = true,
                    collectedTextsOut = headTexts
                )
            }.getOrNull() ?: return

            if (headScan.isUnavailable) {
                stopBurstAndActivateLockout(now, settings.rapidLockoutCooldownMs)
                return
            }

            if (headScan.isPostCaptureReviewScreen) {
                stopBurstOnRideWon(now, "SERVICIO GANADO")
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

            if (!RapidFireEngine.passesPickupFilter(headTexts, settings)) {
                cancelActiveBurst()
                return
            }

            lastAlertFingerprint = headTexts.joinToString("|").hashCode().toString()
            highPriorityArmedUntilMs = maxOf(highPriorityArmedUntilMs, now + HIGH_PRIORITY_WINDOW_MS)
            latestBurstOnConfirmScreen = headScan.isConfirmServiceScreen
            startOrKeepBurst(settings = settings, targetNode = headScan.firstUsefulNode, sourceLabel = "HEADS-UP")
            return
        }

        // 3) GATILLO DIRECTO EN AVISO/CONFIRMACIÓN/LISTA DE LA APP OBJETIVO
        if (!RapidFireEngine.isTargetPackageMatch(settings.rapidTargetPackage, eventPkg, rootPkg)) {
            return
        }

        val wasPreArmed = now < highPriorityArmedUntilMs
        val windowTexts = mutableListOf<String>()

        val scan = runCatching {
            RapidFireEngine.scanAlertWindow(
                root = root,
                keywords = keywords,
                preferredArrivalMinutes = settings.rapidArrivalMinutes,
                allowGenericClickableFallback = wasPreArmed && !activeRideTaken,
                collectedTextsOut = windowTexts
            )
        }.getOrNull() ?: return

        if (scan.isUnavailable) {
            stopBurstAndActivateLockout(now, settings.rapidLockoutCooldownMs)
            return
        }

        if (scan.isPostCaptureReviewScreen) {
            stopBurstOnRideWon(now, "SERVICIO GANADO")
            return
        }

        if (scan.isAvailableListScreen) {
            if (activeRideTaken || wasUnavailableLockedOut) {
                resumeCleanInAvailableList()
            }
            if (!wasPreArmed && scan.firstUsefulNode == null) {
                cancelActiveBurst()
                return
            }
        }

        if (activeRideTaken) {
            cancelActiveBurst()
            return
        }

        if (now < postCaptureHoldUntilMs) return

        if (!RapidFireEngine.passesPickupFilter(windowTexts, settings)) {
            cancelActiveBurst()
            return
        }

        val hasAlertText = RapidFireEngine.isTopServiceAlert(
            texts = windowTexts,
            eventPackage = eventPkg,
            configuredTargetPackage = settings.rapidTargetPackage,
            keywords = keywords
        )
        val canTrigger = scan.isConfirmServiceScreen ||
            (wasPreArmed && !scan.isAvailableListScreen) ||
            hasAlertText ||
            scan.firstUsefulNode != null
        if (!canTrigger) return

        latestBurstOnConfirmScreen = scan.isConfirmServiceScreen
        lastRapidSignature = scan.signature
        val sourceLabel = when {
            scan.isConfirmServiceScreen -> "CONFIRMAR ${settings.rapidArrivalMinutes}m"
            wasPreArmed -> "AVISO"
            else -> "ALERTA"
        }
        startOrKeepBurst(
            settings = settings,
            targetNode = scan.firstUsefulNode,
            sourceLabel = sourceLabel
        )
    }

    private fun startOrKeepBurst(
        settings: BotSettings,
        targetNode: AccessibilityNodeInfo?,
        sourceLabel: String,
    ) {
        if (targetNode != null) {
            latestBurstTargetNode = targetNode
        }
        latestBurstSourceLabel = sourceLabel
        if (rapidBurstJob?.isActive == true) return

        rapidBurstJob = serviceScope.launch {
            val burstStartedAt = System.currentTimeMillis()
            var shotIndex = 0
            try {
                while (isActive &&
                    serviceActive &&
                    shotIndex < MAX_BURST_TAPS &&
                    (System.currentTimeMillis() - burstStartedAt) < BURST_WINDOW_MS
                ) {
                    if (!LicenseSessionGuard.isOperationAuthorized()) break
                    val liveSettings = BotConfig.getSettings(this@InDriverAccessibilityService)
                        .effectiveRapidSettings(BotConfig.PROFILE_RAPID_FIRE)
                    if (!liveSettings.botEnabled) break

                    val loopNow = System.currentTimeMillis()
                    if (activeRideTaken) break
                    if (RapidFireEngine.isLockoutActive(loopNow, unavailableLockUntilMs)) break
                    if (loopNow < postCaptureHoldUntilMs) break

                    val liveKeywords = RapidFireEngine.parseTriggerKeywords(liveSettings.rapidTriggerText)
                    val liveRoot = rootInActiveWindow
                    val livePkg = liveRoot?.packageName?.toString()
                    if (liveRoot != null &&
                        (livePkg == SYSTEM_UI_PACKAGE ||
                            RapidFireEngine.isTargetPackageMatch(liveSettings.rapidTargetPackage, null, livePkg))
                    ) {
                        val liveTexts = mutableListOf<String>()
                        val liveScan = runCatching {
                            RapidFireEngine.scanAlertWindow(
                                root = liveRoot,
                                keywords = liveKeywords,
                                preferredArrivalMinutes = liveSettings.rapidArrivalMinutes,
                                allowGenericClickableFallback = loopNow < highPriorityArmedUntilMs,
                                collectedTextsOut = liveTexts
                            )
                        }.getOrNull()
                        if (liveScan != null) {
                            if (liveScan.isUnavailable) {
                                stopBurstAndActivateLockout(loopNow, liveSettings.rapidLockoutCooldownMs)
                                break
                            }
                            if (liveScan.isPostCaptureReviewScreen) {
                                stopBurstOnRideWon(loopNow, "SERVICIO GANADO")
                                break
                            }
                            if (liveScan.isAvailableListScreen &&
                                loopNow >= highPriorityArmedUntilMs &&
                                liveScan.firstUsefulNode == null
                            ) {
                                break
                            }
                            if (!RapidFireEngine.passesPickupFilter(liveTexts, liveSettings)) {
                                break
                            }
                            latestBurstOnConfirmScreen = liveScan.isConfirmServiceScreen
                            if (liveScan.firstUsefulNode != null) {
                                latestBurstTargetNode = liveScan.firstUsefulNode
                            }
                        }
                    }

                    val safeCooldownMs = liveSettings.rapidCooldownMs.coerceIn(
                        BotConfig.MIN_RAPID_COOLDOWN_MS,
                        BotConfig.MAX_RAPID_COOLDOWN_MS
                    )
                    val elapsedSinceLast = loopNow - lastRapidShotTimestampMs
                    if (lastRapidShotTimestampMs > 0L && elapsedSinceLast < safeCooldownMs) {
                        delay(safeCooldownMs - elapsedSinceLast)
                        val afterWaitNow = System.currentTimeMillis()
                        if (!isActive ||
                            !serviceActive ||
                            activeRideTaken ||
                            afterWaitNow < postCaptureHoldUntilMs ||
                            RapidFireEngine.isLockoutActive(afterWaitNow, unavailableLockUntilMs) ||
                            !BotConfig.getSettings(this@InDriverAccessibilityService).botEnabled
                        ) {
                            break
                        }
                    }

                    val tapped = executeSingleBurstTap(liveSettings, liveKeywords)
                    if (tapped) {
                        shotIndex++
                        lastRapidShotTimestampMs = System.currentTimeMillis()
                        val durationMs = liveSettings.rapidGestureDurationMs.coerceIn(
                            BotConfig.MIN_RAPID_GESTURE_DURATION_MS,
                            BotConfig.MAX_RAPID_GESTURE_DURATION_MS
                        )
                        val shotNum = shotIndex
                        val label = latestBurstSourceLabel
                        reportAsync {
                            val count = BotConfig.incrementAcceptedCount()
                            BotConfig.updateLastOfferSummary("$label RÁFAGA #$shotNum • ${durationMs}ms • Total: $count")
                        }
                    } else if (!liveSettings.rapidDirectCoordinateMode && latestBurstTargetNode == null) {
                        // Esperando que aparezca nodo clickable en ventana objetivo
                    }

                    delay(safeCooldownMs)
                }
            } finally {
                rapidDispatchInFlight = false
                FloatingBubbleService.setAutomationPassThrough(false)
            }
        }
    }

    private suspend fun executeSingleBurstTap(
        settings: BotSettings,
        keywords: List<String>,
    ): Boolean {
        if (activeRideTaken) return false
        val durationMs = settings.rapidGestureDurationMs.coerceIn(
            BotConfig.MIN_RAPID_GESTURE_DURATION_MS,
            BotConfig.MAX_RAPID_GESTURE_DURATION_MS
        )

        if (latestBurstOnConfirmScreen) {
            val confirmNode = latestBurstTargetNode ?: rootInActiveWindow?.let { root ->
                RapidFireEngine.scanAlertWindow(
                    root = root,
                    keywords = keywords,
                    preferredArrivalMinutes = settings.rapidArrivalMinutes,
                    allowGenericClickableFallback = false
                ).firstUsefulNode
            }
            if (confirmNode != null) {
                val clickedConfirm = runCatching {
                    RapidFireEngine.tryClickNodeOrAncestor(confirmNode)
                }.getOrDefault(false)
                if (clickedConfirm) return true

                val confirmCoords = RapidFireEngine.resolveNodeCenterOrFallback(
                    node = confirmNode,
                    fallbackX = settings.rapidTapX,
                    fallbackY = settings.rapidTapY
                )
                if (confirmCoords != null) {
                    return dispatchTapAwaitingCompletion(
                        x = confirmCoords.first,
                        y = confirmCoords.second,
                        durationMs = durationMs
                    )
                }
            }
        }

        if (settings.rapidDirectCoordinateMode && settings.rapidTapX > 0 && settings.rapidTapY > 0) {
            return dispatchTapAwaitingCompletion(
                x = settings.rapidTapX.toFloat(),
                y = settings.rapidTapY.toFloat(),
                durationMs = durationMs
            )
        }

        val activeNode = latestBurstTargetNode ?: rootInActiveWindow?.let { root ->
            RapidFireEngine.scanAlertWindow(
                root = root,
                keywords = keywords,
                preferredArrivalMinutes = settings.rapidArrivalMinutes,
                allowGenericClickableFallback = System.currentTimeMillis() < highPriorityArmedUntilMs
            ).firstUsefulNode
        } ?: return false

        val clicked = runCatching { RapidFireEngine.tryClickNodeOrAncestor(activeNode) }.getOrDefault(false)
        if (clicked) {
            return true
        }

        val coords = RapidFireEngine.resolveNodeCenterOrFallback(
            node = activeNode,
            fallbackX = settings.rapidTapX,
            fallbackY = settings.rapidTapY
        ) ?: return false

        return dispatchTapAwaitingCompletion(
            x = coords.first,
            y = coords.second,
            durationMs = durationMs
        )
    }

    private suspend fun dispatchTapAwaitingCompletion(
        x: Float,
        y: Float,
        durationMs: Long,
    ): Boolean {
        val now = System.currentTimeMillis()
        if (now < postCaptureHoldUntilMs || RapidFireEngine.isLockoutActive(now, unavailableLockUntilMs)) {
            return false
        }
        val completion = CompletableDeferred<Boolean>()
        rapidDispatchInFlight = true
        rapidDispatchStartedAtMs = now
        FloatingBubbleService.setAutomationPassThrough(true)
        return try {
            val dispatched = RapidFireEngine.dispatchUltraFastTap(
                service = this,
                x = x,
                y = y,
                durationMs = durationMs
            ) { ok ->
                completion.complete(ok)
            }
            if (!dispatched) {
                false
            } else {
                withTimeoutOrNull(durationMs + 80L) { completion.await() } ?: true
            }
        } finally {
            rapidDispatchInFlight = false
            FloatingBubbleService.setAutomationPassThrough(false)
        }
    }

    private fun cancelActiveBurst() {
        rapidBurstJob?.cancel()
        rapidBurstJob = null
        latestBurstTargetNode = null
        latestBurstOnConfirmScreen = false
        rapidDispatchInFlight = false
        FloatingBubbleService.setAutomationPassThrough(false)
    }

    private fun stopBurstOnRideWon(now: Long, reason: String) {
        rapidBurstJob?.cancel()
        rapidBurstJob = null
        latestBurstTargetNode = null
        latestBurstOnConfirmScreen = false
        rapidDispatchInFlight = false
        highPriorityArmedUntilMs = 0L
        activeRideTaken = true
        lastActiveRideCheckMs = now
        postCaptureHoldUntilMs = maxOf(postCaptureHoldUntilMs, now + POST_CAPTURE_HOLD_MS)
        lastRapidSignature = "POST_REVIEW"
        FloatingBubbleService.setAutomationPassThrough(false)
        reportAsync {
            BotConfig.updateLastOfferSummary("$reason • Freno inmediato (viaje activo)")
            Log.i(TAG, "$reason • Ráfaga detenida de inmediato")
        }
    }

    private fun stopBurstAndActivateLockout(now: Long, lockoutMs: Long) {
        val safeLockout = lockoutMs.coerceAtLeast(BotConfig.MIN_RAPID_LOCKOUT_MS)
        rapidBurstJob?.cancel()
        rapidBurstJob = null
        latestBurstTargetNode = null
        latestBurstOnConfirmScreen = false
        rapidDispatchInFlight = false
        unavailableLockUntilMs = now + safeLockout
        wasUnavailableLockedOut = true
        activeRideTaken = false
        highPriorityArmedUntilMs = 0L
        postCaptureHoldUntilMs = 0L
        lastRapidSignature = null
        lastAlertFingerprint = null
        FloatingBubbleService.setAutomationPassThrough(false)
        reportAsync {
            BotConfig.updateLastOfferSummary("NO DISPONIBLE • Bloqueo ${safeLockout}ms")
            Log.w(TAG, "Estado NO DISPONIBLE / ban detectado. Bloqueo ${safeLockout}ms")
        }
    }

    private fun resumeCleanInAvailableList() {
        activeRideTaken = false
        wasUnavailableLockedOut = false
        unavailableLockUntilMs = 0L
        postCaptureHoldUntilMs = 0L
        lastRapidSignature = null
        lastAlertFingerprint = null
        latestBurstOnConfirmScreen = false
        reportAsync {
            BotConfig.updateLastOfferSummary("Servicios Disponibles • Listo para capturar")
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
        private const val BURST_WINDOW_MS = 4000L
        private const val MAX_BURST_TAPS = 35
        private const val POST_CAPTURE_HOLD_MS = 2500L
        private const val ACTIVE_RIDE_SCAN_THROTTLE_MS = 400L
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

        fun onBotEnabledChanged(enabled: Boolean) {
            if (!enabled) {
                activeInstance?.get()?.resetActiveModuleRuntimeState()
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
