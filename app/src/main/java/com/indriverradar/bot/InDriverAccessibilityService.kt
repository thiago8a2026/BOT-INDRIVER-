package com.indriverradar.bot

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * Servicio de accesibilidad de ultra baja latencia con dos perfiles independientes:
 * - Perfil inDriver: flujo en 2 pasos encadenados con aritmética 100% en metros:
 *   1) Escaneo de sábana, cálculo en metros y toque automático en la mejor tarjeta ($/km más alto).
 *   2) Disparo inmediato en botón Aceptar (o coordenada X, Y calibrada como respaldo) al abrir detalle,
 *      respetando anti-rebote y bloqueo de 30000 ms tras NO DISPONIBLE.
 * - Perfil Disparo Rápido (P1000): gatillo directo en milisegundos al aparecer aviso/servicio o
 *   coordenada calibrada (X, Y), sin lógica ni dependencia de tiempos de llegada, con anti-rebote
 *   y bloqueo de 30000 ms tras NO DISPONIBLE.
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

    // Estado de flujo en 2 pasos y bloqueo para modo inDriver
    @Volatile
    private var armedInDriverDetailUntilMs: Long = 0L

    @Volatile
    private var lastStep1ScreenHash: Int = 0

    @Volatile
    private var lastInDriverCardTapMs: Long = 0L

    @Volatile
    private var lastInDriverAcceptShotMs: Long = 0L

    @Volatile
    private var inDriverUnavailableLockUntilMs: Long = 0L

    // Estado para modo P1000 / Disparo Rápido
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
        LicenseSessionGuard.revalidateAsync(this)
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
            !settings.minRatePerKm.isFinite() ||
            !settings.maxRatePerKm.isFinite() ||
            (settings.maxRatePerKm > 0.0 && settings.maxRatePerKm < settings.minRatePerKm) ||
            settings.maxDelayMs < settings.minDelayMs
        ) {
            return
        }

        val now = System.currentTimeMillis()
        if (now < inDriverUnavailableLockUntilMs) return

        val isWindowStateChange = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val isStep2Armed = now < armedInDriverDetailUntilMs
        if (!isWindowStateChange && !isStep2Armed && (now - lastReadTimestampMs) < READ_COOLDOWN_MS) {
            return
        }

        val root = rootInActiveWindow ?: return
        val activePackage = (event.packageName ?: root.packageName)?.toString() ?: return
        if (activePackage !in TARGET_PACKAGES) return

        lastReadTimestampMs = now

        val nodeMap = HashMap<Int, AccessibilityNodeInfo>(128)
        val allTexts = ArrayList<String>(96)
        val scanMeta = InDriverTreeScanMeta()
        val rootSnapshot = runCatching {
            captureInDriverSnapshot(
                node = root,
                nextId = intArrayOf(0),
                nodeMap = nodeMap,
                allTexts = allTexts,
                meta = scanMeta
            )
        }.getOrNull() ?: return

        if (scanMeta.hasUnavailableText) {
            activateInDriverLockout(now)
            return
        }

        if (allTexts.isEmpty()) return

        val screenHash = allTexts.hashCode()
        val cards = OfferParser.extractCardsFromSnapshot(rootSnapshot, settings)
        val antiBounceMs = settings.minDelayMs.coerceIn(
            BotConfig.MIN_RAPID_COOLDOWN_MS,
            BotConfig.MAX_RAPID_COOLDOWN_MS
        )
        val tapDurationMs = settings.rapidGestureDurationMs.coerceIn(
            BotConfig.MIN_RAPID_GESTURE_DURATION_MS,
            BotConfig.MAX_RAPID_GESTURE_DURATION_MS
        )

        // PASO 2: Pantalla de detalle/aceptar de una tarjeta (disparo inmediato en milisegundos)
        val isDetailCandidate = cards.size <= 1 && (
            scanMeta.acceptButtonNode != null ||
                (isStep2Armed && (isWindowStateChange || screenHash != lastStep1ScreenHash))
            )

        if (isDetailCandidate) {
            val detailCard = cards.firstOrNull()
            if (!isStep2Armed && detailCard != null && !detailCard.evaluation.matches) {
                if (screenHash != lastScreenHash) {
                    lastScreenHash = screenHash
                    reportAsync {
                        BotConfig.updateLastOfferSummary(
                            "Detalle descartado: ${detailCard.offer.pickupMeters}m+${detailCard.offer.tripMeters}m=${detailCard.offer.totalMeters}m • " +
                                "$${detailCard.offer.fare.roundToInt()} ($${detailCard.offer.ratePerKm.roundToInt()}/km) -> ${detailCard.evaluation.reason}"
                        )
                    }
                }
                return
            }

            if ((now - lastInDriverAcceptShotMs) < antiBounceMs) return

            val acceptNode = scanMeta.acceptButtonNode
            if (acceptNode != null) {
                lastInDriverAcceptShotMs = now
                lastProcessedTimestampMs = now
                lastScreenHash = screenHash
                if (detailCard != null) lastOfferSignature = detailCard.offer.signature
                armedInDriverDetailUntilMs = 0L

                val clicked = runCatching { RapidFireEngine.tryClickNodeOrAncestor(acceptNode) }.getOrDefault(false)
                if (clicked) {
                    val summaryMetrics = detailCard?.let {
                        "${it.offer.pickupMeters}m+${it.offer.tripMeters}m=${it.offer.totalMeters}m • $${it.offer.ratePerKm.roundToInt()}/km"
                    } ?: "Botón Aceptar"
                    reportAsync {
                        val count = BotConfig.incrementAcceptedCount()
                        BotConfig.updateLastOfferSummary("inDriver ACEPTADA ($summaryMetrics) • Total: $count")
                        Log.i(TAG, "Paso 2 Aceptar ejecutado ($summaryMetrics). Total: $count")
                    }
                    return
                }

                val coords = RapidFireEngine.resolveNodeCenterOrFallback(
                    node = acceptNode,
                    fallbackX = settings.inDriverAcceptX,
                    fallbackY = settings.inDriverAcceptY
                )
                if (coords != null) {
                    val dispatched = RapidFireEngine.dispatchUltraFastTap(
                        service = this,
                        x = coords.first,
                        y = coords.second,
                        durationMs = tapDurationMs
                    ) { ok ->
                        if (ok) {
                            reportAsync {
                                val count = BotConfig.incrementAcceptedCount()
                                BotConfig.updateLastOfferSummary(
                                    "inDriver ACEPTADA gesto (${coords.first.toInt()}, ${coords.second.toInt()}) • Total: $count"
                                )
                            }
                        }
                    }
                    if (dispatched) return
                }
            } else if (isStep2Armed && settings.inDriverAcceptX > 0 && settings.inDriverAcceptY > 0) {
                lastInDriverAcceptShotMs = now
                lastProcessedTimestampMs = now
                lastScreenHash = screenHash
                armedInDriverDetailUntilMs = 0L

                val fallbackX = settings.inDriverAcceptX.toFloat()
                val fallbackY = settings.inDriverAcceptY.toFloat()
                RapidFireEngine.dispatchUltraFastTap(
                    service = this,
                    x = fallbackX,
                    y = fallbackY,
                    durationMs = tapDurationMs
                ) { ok ->
                    if (ok) {
                        reportAsync {
                            val count = BotConfig.incrementAcceptedCount()
                            BotConfig.updateLastOfferSummary(
                                "inDriver RESPALDO (${fallbackX.toInt()}, ${fallbackY.toInt()}) • Total: $count"
                            )
                        }
                    }
                }
                return
            }
        }

        // PASO 1: Escaneo completo de sábana (todas las tarjetas visibles en metros -> mejor $/km)
        if (cards.isEmpty()) return

        if (screenHash == lastScreenHash &&
            (now - lastProcessedTimestampMs) < SAME_SCREEN_COOLDOWN_MS
        ) {
            return
        }
        lastScreenHash = screenHash

        val bestCard = OfferParser.selectBestCard(cards)
        if (bestCard == null) {
            val highestSeen = cards.maxByOrNull { it.offer.ratePerKm }
            reportAsync {
                val extra = highestSeen?.let {
                    " | Mayor vista: ${it.offer.pickupMeters}m+${it.offer.tripMeters}m=${it.offer.totalMeters}m ($${it.offer.ratePerKm.roundToInt()}/km -> ${it.evaluation.reason})"
                }.orEmpty()
                BotConfig.updateLastOfferSummary("Sábana (${cards.size} tarjetas): sin coincidencias$extra")
            }
            return
        }

        val bestNode = nodeMap[bestCard.nodeId] ?: return

        // Si la tarjeta ganadora ya contiene un botón Aceptar directo dentro de su propio subárbol
        val inlineAcceptNode = findAcceptButtonInSubtree(bestNode)
        if (inlineAcceptNode != null) {
            if ((now - lastInDriverAcceptShotMs) < antiBounceMs) return
            if (bestCard.offer.signature == lastOfferSignature &&
                (now - lastProcessedTimestampMs) < DUPLICATE_COOLDOWN_MS
            ) {
                return
            }

            lastInDriverAcceptShotMs = now
            lastOfferSignature = bestCard.offer.signature
            lastProcessedTimestampMs = now
            armedInDriverDetailUntilMs = 0L

            val clickedInline = runCatching {
                RapidFireEngine.tryClickNodeOrAncestor(inlineAcceptNode)
            }.getOrDefault(false)
            if (clickedInline) {
                reportAsync {
                    val count = BotConfig.incrementAcceptedCount()
                    BotConfig.updateLastOfferSummary(
                        "Sábana (${cards.size}) ACEPTADA: ${bestCard.offer.pickupMeters}m+${bestCard.offer.tripMeters}m=${bestCard.offer.totalMeters}m • " +
                            "$${bestCard.offer.fare.roundToInt()} ($${bestCard.offer.ratePerKm.roundToInt()}/km) • Total: $count"
                    )
                }
                return
            }
        }

        if ((now - lastInDriverCardTapMs) < INDRIVER_CARD_TAP_COOLDOWN_MS) return
        if (bestCard.offer.signature == lastOfferSignature &&
            (now - lastProcessedTimestampMs) < DUPLICATE_COOLDOWN_MS
        ) {
            return
        }

        lastInDriverCardTapMs = now
        lastOfferSignature = bestCard.offer.signature
        lastProcessedTimestampMs = now
        lastStep1ScreenHash = screenHash
        armedInDriverDetailUntilMs = now + INDRIVER_STEP2_WINDOW_MS

        reportAsync {
            BotConfig.updateLastOfferSummary(
                "Sábana (${cards.size}): Mejor ${bestCard.offer.pickupMeters}m+${bestCard.offer.tripMeters}m=${bestCard.offer.totalMeters}m • " +
                    "$${bestCard.offer.fare.roundToInt()} ($${bestCard.offer.ratePerKm.roundToInt()}/km) -> Abriendo"
            )
        }

        val clickedCard = runCatching { RapidFireEngine.tryClickNodeOrAncestor(bestNode) }.getOrDefault(false)
        if (!clickedCard) {
            val rect = Rect()
            bestNode.getBoundsInScreen(rect)
            if (!rect.isEmpty && rect.centerX() > 0 && rect.centerY() > 0) {
                RapidFireEngine.dispatchUltraFastTap(
                    service = this,
                    x = rect.centerX().toFloat(),
                    y = rect.centerY().toFloat(),
                    durationMs = tapDurationMs
                )
            } else {
                armedInDriverDetailUntilMs = 0L
            }
        }
    }

    private fun activateInDriverLockout(now: Long) {
        inDriverUnavailableLockUntilMs = now + BotConfig.INDRIVER_UNAVAILABLE_LOCKOUT_MS
        armedInDriverDetailUntilMs = 0L
        pendingClickJob?.cancel()
        reportAsync {
            BotConfig.updateLastOfferSummary(
                "inDriver NO DISPONIBLE • Bloqueo ${BotConfig.INDRIVER_UNAVAILABLE_LOCKOUT_MS}ms"
            )
            Log.w(TAG, "Estado NO DISPONIBLE en inDriver. Bloqueo ${BotConfig.INDRIVER_UNAVAILABLE_LOCKOUT_MS}ms")
        }
    }

    private fun captureInDriverSnapshot(
        node: AccessibilityNodeInfo,
        nextId: IntArray,
        nodeMap: MutableMap<Int, AccessibilityNodeInfo>,
        allTexts: MutableList<String>,
        meta: InDriverTreeScanMeta,
    ): OfferNodeSnapshot? {
        if (nextId[0] >= MAX_INDRIVER_NODES) return null

        val myId = nextId[0]++
        nodeMap[myId] = node

        val nodeTexts = ArrayList<String>(4)
        val rawText = node.text?.toString()?.trim()
        val rawDesc = node.contentDescription?.toString()?.trim()

        if (!rawText.isNullOrEmpty()) {
            nodeTexts.add(rawText)
            allTexts.add(rawText)
            if (rawText.contains(UNAVAILABLE_KEYWORD, ignoreCase = true)) {
                meta.hasUnavailableText = true
            }
        }
        if (!rawDesc.isNullOrEmpty() && rawDesc != rawText) {
            nodeTexts.add(rawDesc)
            allTexts.add(rawDesc)
            if (rawDesc.contains(UNAVAILABLE_KEYWORD, ignoreCase = true)) {
                meta.hasUnavailableText = true
            }
        }

        if (meta.acceptButtonNode == null && isAcceptKeywordNode(rawText, rawDesc)) {
            meta.acceptButtonNode = node
        }

        val childSnapshots = ArrayList<OfferNodeSnapshot>(node.childCount.coerceAtLeast(0))
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val snap = captureInDriverSnapshot(child, nextId, nodeMap, allTexts, meta)
            if (snap != null) {
                childSnapshots.add(snap)
            }
        }

        return OfferNodeSnapshot(
            nodeId = myId,
            texts = nodeTexts,
            isClickable = node.isClickable,
            children = childSnapshots
        )
    }

    private fun findAcceptButtonInSubtree(node: AccessibilityNodeInfo, visited: IntArray = intArrayOf(0)): AccessibilityNodeInfo? {
        if (visited[0] >= 50) return null
        visited[0]++

        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()
        if (isAcceptKeywordNode(text, desc)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findAcceptButtonInSubtree(child, visited)
            if (found != null) return found
        }
        return null
    }

    private fun isAcceptKeywordNode(text: String?, desc: String?): Boolean {
        return ACCEPT_KEYWORDS.any { kw ->
            (!text.isNullOrEmpty() && text.contains(kw, ignoreCase = true)) ||
                (!desc.isNullOrEmpty() && desc.contains(kw, ignoreCase = true))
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

        // 3) GATILLO DIRECTO EN AVISO/SERVICIO DE LA APP OBJETIVO (sin esperar minutos de llegada)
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
            highPriorityArmedUntilMs = 0L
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

    private class InDriverTreeScanMeta(
        var acceptButtonNode: AccessibilityNodeInfo? = null,
        var hasUnavailableText: Boolean = false,
    )

    companion object {
        private const val TAG = "InDriverA11yService"
        private const val MAX_INDRIVER_NODES = 220
        private const val READ_COOLDOWN_MS = 60L
        private const val SAME_SCREEN_COOLDOWN_MS = 120L
        private const val INDRIVER_CARD_TAP_COOLDOWN_MS = 250L
        private const val INDRIVER_STEP2_WINDOW_MS = 3500L
        private const val DUPLICATE_COOLDOWN_MS = 1800L
        private const val HIGH_PRIORITY_WINDOW_MS = 4000L
        private const val POST_CAPTURE_HOLD_MS = 2500L
        private const val DISPATCH_IN_FLIGHT_TIMEOUT_MS = 180L
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val UNAVAILABLE_KEYWORD = "NO DISPONIBLE"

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
