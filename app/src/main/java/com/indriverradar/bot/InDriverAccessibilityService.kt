package com.indriverradar.bot

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.graphics.Rect
import android.os.Bundle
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

    @Volatile
    private var lastAuditScreenHash: Int = 0

    @Volatile
    private var lastEvalToastMs: Long = 0L

    @Volatile
    private var lastEvalToastScreenHash: Int = 0

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    // Estado de flujo en 2 pasos y bloqueo para modo inDriver
    @Volatile
    private var armedInDriverDetailUntilMs: Long = 0L

    @Volatile
    private var armedInDriverOffer: ParsedOffer? = null

    @Volatile
    private var lastStep1ScreenHash: Int = 0

    @Volatile
    private var lastInDriverCardTapMs: Long = 0L

    @Volatile
    private var lastInDriverAcceptShotMs: Long = 0L

    @Volatile
    private var inDriverUnavailableLockUntilMs: Long = 0L

    // Estado de contraoferta automática (ícono lápiz -> Ofrece tu tarifa)
    @Volatile
    private var pendingCounterOfferAmount: Int = 0

    @Volatile
    private var pendingCounterOfferSignature: String? = null

    @Volatile
    private var pendingCounterOfferUntilMs: Long = 0L

    @Volatile
    private var pendingCounterPencilTappedAtMs: Long = 0L

    @Volatile
    private var lastCounterTextSetAtMs: Long = 0L

    @Volatile
    private var lastCounterOfferShotMs: Long = 0L

    @Volatile
    private var lastCounterSubmittedSignature: String? = null

    @Volatile
    private var lastCounterSubmittedAtMs: Long = 0L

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
                    type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                    type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                ) {
                    handleInDriverEvent(event, settings)
                }
            }
            BotProfile.RAPID_FIRE -> handleRapidFireEvent(event, settings)
        }
    }

    private fun handleInDriverEvent(event: AccessibilityEvent, settings: BotSettings) {
        if (settings.maxPickupMeters < 0 ||
            !settings.ratePer1000m.isFinite() ||
            settings.ratePer1000m <= 0.0 ||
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
        if (cards.isNotEmpty() && screenHash != lastAuditScreenHash) {
            lastAuditScreenHash = screenHash
            val preview = cards.maxByOrNull { it.offer.ratePerKm }
            if (preview != null) {
                showLiveEvalToastIfDue(
                    now = now,
                    screenHash = screenHash,
                    totalMeters = preview.offer.totalMeters,
                    requiredFare = preview.evaluation.requiredFare,
                    offerFare = preview.offer.fare,
                    actionLabel = preview.evaluation.decisionLabel
                )
            }
            reportAsync {
                for (card in cards) {
                    val o = card.offer
                    val e = card.evaluation
                    Log.i(
                        TAG,
                        "T:${o.totalMeters}m (R:${o.pickupMeters}m+V:${o.tripMeters}m) | " +
                            "Min:${e.requiredFare.roundToInt()} | Of:${o.fare.roundToInt()} | ${e.decisionLabel}"
                    )
                }
            }
        }
        val antiBounceMs = settings.minDelayMs.coerceIn(
            BotConfig.MIN_RAPID_COOLDOWN_MS,
            BotConfig.MAX_RAPID_COOLDOWN_MS
        )
        val tapDurationMs = settings.rapidGestureDurationMs.coerceIn(
            BotConfig.MIN_RAPID_GESTURE_DURATION_MS,
            BotConfig.MAX_RAPID_GESTURE_DURATION_MS
        )

        if (pendingCounterOfferAmount > 0 && now < pendingCounterOfferUntilMs) {
            if (handlePendingCounterOfferStep(now, scanMeta, tapDurationMs)) {
                return
            }
        } else if (pendingCounterOfferAmount > 0 && now >= pendingCounterOfferUntilMs) {
            clearPendingCounterOffer()
        }

        // PASO 2: Pantalla de detalle/aceptar de una tarjeta (siempre valida oferta vs requiredFare)
        val isDetailCandidate = cards.size <= 1 && (
            scanMeta.acceptButtonNode != null ||
                scanMeta.pencilButtonNode != null ||
                (isStep2Armed && (isWindowStateChange || screenHash != lastStep1ScreenHash))
            )

        if (isDetailCandidate) {
            val detailOffer = cards.firstOrNull()?.offer ?: OfferParser.parseFromTexts(allTexts)
            val evaluatedDetail = detailOffer?.let { OfferParser.evaluate(it, settings) }

            if (evaluatedDetail != null && !evaluatedDetail.matches) {
                armedInDriverDetailUntilMs = 0L
                armedInDriverOffer = null
                if (evaluatedDetail.action == OfferAction.COUNTER_OFFER &&
                    settings.counterOfferEnabled
                ) {
                    executeInDriverCounterOffer(
                        offer = evaluatedDetail.offer,
                        settings = settings,
                        now = now,
                        antiBounceMs = antiBounceMs,
                        tapDurationMs = tapDurationMs,
                        targetNode = scanMeta.pencilButtonNode,
                        tapCardInstead = false,
                        scanMeta = scanMeta
                    )
                    return
                }
                if (screenHash != lastScreenHash) {
                    lastScreenHash = screenHash
                    showLiveEvalToastIfDue(
                        now = now,
                        screenHash = screenHash,
                        totalMeters = evaluatedDetail.offer.totalMeters,
                        requiredFare = evaluatedDetail.requiredFare,
                        offerFare = evaluatedDetail.offer.fare,
                        actionLabel = evaluatedDetail.decisionLabel
                    )
                    reportAsync {
                        BotConfig.updateLastOfferSummary(
                            "DESCARTADA T:${evaluatedDetail.offer.totalMeters}m | " +
                                "Min:${evaluatedDetail.requiredFare.roundToInt()} | " +
                                "Of:${evaluatedDetail.offer.fare.roundToInt()}"
                        )
                    }
                }
                return
            }

            // Nunca aceptar a ciegas si no hay oferta validada ni paso 2 armado desde una tarjeta válida
            val offerToAccept = evaluatedDetail?.offer ?: if (isStep2Armed) armedInDriverOffer else null
            if (offerToAccept == null) {
                armedInDriverDetailUntilMs = 0L
                armedInDriverOffer = null
                return
            }

            if ((now - lastInDriverAcceptShotMs) < antiBounceMs) return

            val acceptNode = scanMeta.acceptButtonNode
            if (acceptNode != null) {
                executeInDriverAccept(
                    offer = offerToAccept,
                    settings = settings,
                    now = now,
                    screenHash = screenHash,
                    acceptNode = acceptNode,
                    liveScreenTexts = allTexts,
                    tapDurationMs = tapDurationMs,
                    allowFallbackCoords = true
                )
                return
            } else if (isStep2Armed && armedInDriverOffer != null &&
                settings.inDriverAcceptX > 0 && settings.inDriverAcceptY > 0
            ) {
                executeInDriverAccept(
                    offer = offerToAccept,
                    settings = settings,
                    now = now,
                    screenHash = screenHash,
                    acceptNode = null,
                    liveScreenTexts = allTexts,
                    tapDurationMs = tapDurationMs,
                    allowFallbackCoords = true
                )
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
        val bestCounterCard = if (bestCard == null && settings.counterOfferEnabled) {
            OfferParser.selectBestCounterOfferCard(cards)
        } else {
            null
        }

        if (bestCard == null && bestCounterCard == null) {
            val highestSeen = cards.maxByOrNull { it.offer.ratePerKm }
            reportAsync {
                val extra = highestSeen?.let {
                    " | T:${it.offer.totalMeters}m | Min:${it.evaluation.requiredFare.roundToInt()} | Of:${it.offer.fare.roundToInt()}"
                }.orEmpty()
                BotConfig.updateLastOfferSummary("Sábana (${cards.size}): sin coincidencias$extra")
            }
            return
        }

        if (bestCard == null && bestCounterCard != null) {
            val counterNode = nodeMap[bestCounterCard.nodeId] ?: return
            val inlinePencil = findPencilButtonInSubtree(counterNode)
            val usePencilDirect = inlinePencil != null
            if (!usePencilDirect && (now - lastInDriverCardTapMs) < INDRIVER_CARD_TAP_COOLDOWN_MS) return
            if (bestCounterCard.offer.signature == lastOfferSignature &&
                (now - lastProcessedTimestampMs) < DUPLICATE_COOLDOWN_MS
            ) {
                return
            }
            lastStep1ScreenHash = screenHash
            lastOfferSignature = bestCounterCard.offer.signature
            lastProcessedTimestampMs = now
            if (!usePencilDirect) lastInDriverCardTapMs = now
            executeInDriverCounterOffer(
                offer = bestCounterCard.offer,
                settings = settings,
                now = now,
                antiBounceMs = antiBounceMs,
                tapDurationMs = tapDurationMs,
                targetNode = inlinePencil ?: counterNode,
                tapCardInstead = !usePencilDirect,
                scanMeta = scanMeta
            )
            return
        }

        clearPendingCounterOffer()
        val winningCard = bestCard ?: return
        val bestNode = nodeMap[winningCard.nodeId] ?: return

        // Si la tarjeta ganadora ya contiene un botón Aceptar directo dentro de su propio subárbol
        val inlineAcceptNode = findAcceptButtonInSubtree(bestNode)
        if (inlineAcceptNode != null) {
            if ((now - lastInDriverAcceptShotMs) < antiBounceMs) return
            if (winningCard.offer.signature == lastOfferSignature &&
                (now - lastProcessedTimestampMs) < DUPLICATE_COOLDOWN_MS
            ) {
                return
            }
            executeInDriverAccept(
                offer = winningCard.offer,
                settings = settings,
                now = now,
                screenHash = screenHash,
                acceptNode = inlineAcceptNode,
                liveScreenTexts = allTexts,
                tapDurationMs = tapDurationMs,
                allowFallbackCoords = false
            )
            return
        }

        if ((now - lastInDriverCardTapMs) < INDRIVER_CARD_TAP_COOLDOWN_MS) return
        if (winningCard.offer.signature == lastOfferSignature &&
            (now - lastProcessedTimestampMs) < DUPLICATE_COOLDOWN_MS
        ) {
            return
        }

        // Doble validación en el punto de abrir tarjeta para Paso 2
        val verifiedStep1 = verifyOfferForAction(winningCard.offer, settings, allTexts)
        if (verifiedStep1.action != OfferAction.ACCEPT) return

        lastInDriverCardTapMs = now
        lastOfferSignature = winningCard.offer.signature
        lastProcessedTimestampMs = now
        lastStep1ScreenHash = screenHash
        armedInDriverDetailUntilMs = now + INDRIVER_STEP2_WINDOW_MS
        armedInDriverOffer = verifiedStep1.offer

        reportAsync {
            BotConfig.updateLastOfferSummary(
                "Abriendo ACCEPT • T:${verifiedStep1.offer.totalMeters}m | " +
                    "Min:${verifiedStep1.requiredFare.roundToInt()} | Of:${verifiedStep1.offer.fare.roundToInt()}"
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
                armedInDriverOffer = null
            }
        }
    }

    private fun activateInDriverLockout(now: Long) {
        inDriverUnavailableLockUntilMs = now + BotConfig.INDRIVER_UNAVAILABLE_LOCKOUT_MS
        armedInDriverDetailUntilMs = 0L
        armedInDriverOffer = null
        clearPendingCounterOffer()
        pendingClickJob?.cancel()
        reportAsync {
            BotConfig.updateLastOfferSummary(
                "inDriver NO DISPONIBLE • Bloqueo ${BotConfig.INDRIVER_UNAVAILABLE_LOCKOUT_MS}ms"
            )
            Log.w(TAG, "Estado NO DISPONIBLE en inDriver. Bloqueo ${BotConfig.INDRIVER_UNAVAILABLE_LOCKOUT_MS}ms")
        }
    }

    /**
     * Recalcula exactamente pickupMeters, tripMeters, totalMeters y requiredFare en el instante
     * previo a ejecutar ACCEPT o COUNTER, contrastando además con la tarifa viva visible en pantalla.
     */
    private fun verifyOfferForAction(
        offer: ParsedOffer,
        settings: BotSettings,
        liveScreenTexts: List<String>,
    ): OfferEvaluation {
        val pickupMeters = offer.pickupMeters
        val tripMeters = offer.tripMeters
        val totalMeters = pickupMeters + tripMeters
        val liveFare = OfferParser.extractFareFromTexts(liveScreenTexts)
        val effectiveFare = if (liveFare != null && liveFare < offer.fare) liveFare else offer.fare
        val effectiveOffer = offer.copy(
            pickupMeters = pickupMeters,
            tripMeters = tripMeters,
            totalMeters = totalMeters,
            fare = effectiveFare,
            ratePerKm = if (totalMeters > 0) (effectiveFare / totalMeters.toDouble()) * 1000.0 else 0.0
        )
        return OfferParser.evaluate(effectiveOffer, settings)
    }

    private fun executeInDriverAccept(
        offer: ParsedOffer,
        settings: BotSettings,
        now: Long,
        screenHash: Int,
        acceptNode: AccessibilityNodeInfo?,
        liveScreenTexts: List<String>,
        tapDurationMs: Long,
        allowFallbackCoords: Boolean,
    ): Boolean {
        val evaluation = verifyOfferForAction(offer, settings, liveScreenTexts)
        val verifiedOffer = evaluation.offer
        val requiredFare = (verifiedOffer.totalMeters / 1000.0) * settings.ratePer1000m

        showLiveEvalToastIfDue(
            now = now,
            screenHash = screenHash,
            totalMeters = verifiedOffer.totalMeters,
            requiredFare = requiredFare,
            offerFare = verifiedOffer.fare,
            actionLabel = evaluation.decisionLabel,
            force = true
        )

        // Guardia física estricta: jamás aceptar si pickup > max o offer < requiredFare
        if (verifiedOffer.pickupMeters > settings.maxPickupMeters ||
            verifiedOffer.fare < requiredFare ||
            evaluation.action != OfferAction.ACCEPT
        ) {
            armedInDriverDetailUntilMs = 0L
            armedInDriverOffer = null
            Log.w(
                TAG,
                "BLOQUEADO ACCEPT: T:${verifiedOffer.totalMeters}m | Min:${requiredFare.roundToInt()} | Of:${verifiedOffer.fare.roundToInt()}"
            )
            return false
        }

        lastInDriverAcceptShotMs = now
        lastProcessedTimestampMs = now
        lastScreenHash = screenHash
        lastOfferSignature = verifiedOffer.signature
        armedInDriverDetailUntilMs = 0L
        armedInDriverOffer = null

        val metrics = "T:${verifiedOffer.totalMeters}m | Min:${requiredFare.roundToInt()} | Of:${verifiedOffer.fare.roundToInt()}"
        if (acceptNode != null) {
            val clicked = runCatching { RapidFireEngine.tryClickNodeOrAncestor(acceptNode) }.getOrDefault(false)
            if (clicked) {
                reportAsync {
                    val count = BotConfig.incrementAcceptedCount()
                    BotConfig.updateLastOfferSummary("ACCEPT ($metrics) • Total: $count")
                    Log.i(TAG, "ACCEPT ejecutado ($metrics). Total: $count")
                }
                return true
            }

            val coords = RapidFireEngine.resolveNodeCenterOrFallback(
                node = acceptNode,
                fallbackX = if (allowFallbackCoords) settings.inDriverAcceptX else 0,
                fallbackY = if (allowFallbackCoords) settings.inDriverAcceptY else 0
            )
            if (coords != null) {
                return RapidFireEngine.dispatchUltraFastTap(
                    service = this,
                    x = coords.first,
                    y = coords.second,
                    durationMs = tapDurationMs
                ) { ok ->
                    if (ok) {
                        reportAsync {
                            val count = BotConfig.incrementAcceptedCount()
                            BotConfig.updateLastOfferSummary("ACCEPT gesto ($metrics) • Total: $count")
                        }
                    }
                }
            }
            return false
        }

        if (allowFallbackCoords && settings.inDriverAcceptX > 0 && settings.inDriverAcceptY > 0) {
            return RapidFireEngine.dispatchUltraFastTap(
                service = this,
                x = settings.inDriverAcceptX.toFloat(),
                y = settings.inDriverAcceptY.toFloat(),
                durationMs = tapDurationMs
            ) { ok ->
                if (ok) {
                    reportAsync {
                        val count = BotConfig.incrementAcceptedCount()
                        BotConfig.updateLastOfferSummary("ACCEPT respaldo ($metrics) • Total: $count")
                    }
                }
            }
        }
        return false
    }

    private fun executeInDriverCounterOffer(
        offer: ParsedOffer,
        settings: BotSettings,
        now: Long,
        antiBounceMs: Long,
        tapDurationMs: Long,
        targetNode: AccessibilityNodeInfo?,
        tapCardInstead: Boolean,
        scanMeta: InDriverTreeScanMeta,
    ): Boolean {
        val totalMeters = offer.pickupMeters + offer.tripMeters
        val requiredFare = (totalMeters / 1000.0) * settings.ratePer1000m
        val eval = OfferParser.evaluate(offer.copy(totalMeters = totalMeters), settings)
        val counterAmount = eval.counterOfferAmount

        showLiveEvalToastIfDue(
            now = now,
            screenHash = lastScreenHash,
            totalMeters = totalMeters,
            requiredFare = requiredFare,
            offerFare = offer.fare,
            actionLabel = eval.decisionLabel,
            force = true
        )

        if (!settings.counterOfferEnabled ||
            offer.pickupMeters > settings.maxPickupMeters ||
            offer.fare >= requiredFare ||
            eval.action != OfferAction.COUNTER_OFFER ||
            counterAmount == null
        ) {
            return false
        }

        if ((now - lastCounterOfferShotMs) < antiBounceMs) return false
        if (offer.signature == lastCounterSubmittedSignature &&
            (now - lastCounterSubmittedAtMs) < COUNTER_DUPLICATE_COOLDOWN_MS
        ) {
            return false
        }

        pendingCounterOfferAmount = counterAmount
        pendingCounterOfferSignature = offer.signature
        pendingCounterOfferUntilMs = now + COUNTER_OFFER_WINDOW_MS
        pendingCounterPencilTappedAtMs = 0L
        lastCounterTextSetAtMs = 0L

        if (!tapCardInstead && handlePendingCounterOfferStep(now, scanMeta, tapDurationMs)) {
            return true
        }
        if (targetNode != null) {
            if (!tapCardInstead) pendingCounterPencilTappedAtMs = now
            clickNodeOrBounds(targetNode, tapDurationMs)
            reportAsync {
                BotConfig.updateLastOfferSummary(
                    "COUNTER $$counterAmount • T:${totalMeters}m | Min:${requiredFare.roundToInt()} | Of:${offer.fare.roundToInt()}"
                )
            }
            return true
        }
        return false
    }

    private fun showLiveEvalToastIfDue(
        now: Long,
        screenHash: Int,
        totalMeters: Int,
        requiredFare: Double,
        offerFare: Double,
        actionLabel: String,
        force: Boolean = false,
    ) {
        if (!force && (screenHash == lastEvalToastScreenHash || (now - lastEvalToastMs) < EVAL_TOAST_COOLDOWN_MS)) {
            return
        }
        lastEvalToastMs = now
        lastEvalToastScreenHash = screenHash
        val msg = "T:${totalMeters}m | Min:${requiredFare.roundToInt()} | Of:${offerFare.roundToInt()} ($actionLabel)"
        mainHandler.post {
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun clearPendingCounterOffer() {
        pendingCounterOfferAmount = 0
        pendingCounterOfferSignature = null
        pendingCounterOfferUntilMs = 0L
        pendingCounterPencilTappedAtMs = 0L
        lastCounterTextSetAtMs = 0L
    }

    private fun handlePendingCounterOfferStep(
        now: Long,
        scanMeta: InDriverTreeScanMeta,
        tapDurationMs: Long,
    ): Boolean {
        val targetAmount = pendingCounterOfferAmount
        if (targetAmount <= 0) return false
        val targetStr = targetAmount.toString()

        val inputNode = scanMeta.counterInputNode
        if (inputNode != null) {
            val currentDigits = inputNode.text?.toString().orEmpty().filter { it.isDigit() }
            if (currentDigits != targetStr) {
                if ((now - lastCounterTextSetAtMs) >= 120L) {
                    runCatching { inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, targetStr)
                    }
                    val setOk = runCatching {
                        inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    }.getOrDefault(false)
                    if (setOk) {
                        lastCounterTextSetAtMs = now
                        pendingCounterOfferUntilMs = now + COUNTER_OFFER_WINDOW_MS
                    }
                }
                return true
            }

            val submitNode = scanMeta.counterSubmitNode ?: scanMeta.acceptButtonNode
            if (submitNode != null && submitNode.isEnabled) {
                val sent = clickNodeOrBounds(submitNode, tapDurationMs)
                if (sent) {
                    val sig = pendingCounterOfferSignature
                    lastCounterSubmittedSignature = sig
                    lastCounterSubmittedAtMs = now
                    lastCounterOfferShotMs = now
                    if (sig != null) lastOfferSignature = sig
                    lastProcessedTimestampMs = now
                    armedInDriverDetailUntilMs = 0L
                    clearPendingCounterOffer()
                    reportAsync {
                        val count = BotConfig.incrementAcceptedCount()
                        BotConfig.updateLastOfferSummary(
                            "inDriver CONTRAOFERTA enviada: $$targetAmount • Total: $count"
                        )
                    }
                }
                return true
            }
            return true
        }

        val pencilNode = scanMeta.pencilButtonNode
        if (pencilNode != null) {
            if ((now - pendingCounterPencilTappedAtMs) >= 350L) {
                pendingCounterPencilTappedAtMs = now
                pendingCounterOfferUntilMs = now + COUNTER_OFFER_WINDOW_MS
                clickNodeOrBounds(pencilNode, tapDurationMs)
                reportAsync {
                    BotConfig.updateLastOfferSummary(
                        "inDriver CONTRAOFERTA: pulsando lápiz -> $$targetAmount"
                    )
                }
            }
            return true
        }

        return false
    }

    private fun clickNodeOrBounds(node: AccessibilityNodeInfo, tapDurationMs: Long): Boolean {
        val clicked = runCatching { RapidFireEngine.tryClickNodeOrAncestor(node) }.getOrDefault(false)
        if (clicked) return true
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty && rect.centerX() > 0 && rect.centerY() > 0) {
            return RapidFireEngine.dispatchUltraFastTap(
                service = this,
                x = rect.centerX().toFloat(),
                y = rect.centerY().toFloat(),
                durationMs = tapDurationMs
            )
        }
        return false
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

        val rawId = node.viewIdResourceName?.trim()
        if (meta.acceptButtonNode == null && isAcceptKeywordNode(rawText, rawDesc)) {
            meta.acceptButtonNode = node
        }
        if (meta.pencilButtonNode == null && isPencilCounterNode(node, rawText, rawDesc, rawId)) {
            meta.pencilButtonNode = node
        }
        if (meta.counterInputNode == null && isCounterInputNode(node, rawId)) {
            meta.counterInputNode = node
        }
        if (meta.counterSubmitNode == null && isCounterSubmitNode(node, rawText, rawDesc, rawId)) {
            meta.counterSubmitNode = node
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

    private fun findPencilButtonInSubtree(node: AccessibilityNodeInfo, visited: IntArray = intArrayOf(0)): AccessibilityNodeInfo? {
        if (visited[0] >= 50) return null
        visited[0]++

        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()
        val viewId = node.viewIdResourceName?.trim()
        if (isPencilCounterNode(node, text, desc, viewId)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findPencilButtonInSubtree(child, visited)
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

    private fun isPencilCounterNode(
        node: AccessibilityNodeInfo,
        text: String?,
        desc: String?,
        viewId: String?,
    ): Boolean {
        if (!node.isEnabled || !node.isVisibleToUser) return false
        val matchesText = PENCIL_KEYWORDS.any { kw ->
            (!text.isNullOrEmpty() && text.contains(kw, ignoreCase = true)) ||
                (!desc.isNullOrEmpty() && desc.contains(kw, ignoreCase = true))
        }
        if (matchesText) return true
        if (!viewId.isNullOrEmpty()) {
            val excludedId = COUNTER_EXCLUDED_KEYWORDS.any { viewId.contains(it, ignoreCase = true) }
            if (!excludedId && PENCIL_VIEW_ID_KEYWORDS.any { viewId.contains(it, ignoreCase = true) }) {
                return node.isClickable || node.parent?.isClickable == true
            }
        }
        return false
    }

    private fun isCounterInputNode(node: AccessibilityNodeInfo, viewId: String?): Boolean {
        if (!node.isEnabled || !node.isVisibleToUser) return false
        val isEdit = node.isEditable || node.className?.toString()?.contains("EditText", ignoreCase = true) == true
        if (!isEdit) return false
        if (!viewId.isNullOrEmpty() && INPUT_EXCLUDED_ID_KEYWORDS.any { viewId.contains(it, ignoreCase = true) }) {
            return false
        }
        return true
    }

    private fun isCounterSubmitNode(
        node: AccessibilityNodeInfo,
        text: String?,
        desc: String?,
        viewId: String?,
    ): Boolean {
        if (!node.isEnabled || !node.isVisibleToUser) return false
        if (isPencilCounterNode(node, text, desc, viewId)) return false
        val isExcludedText = COUNTER_EXCLUDED_KEYWORDS.any { kw ->
            (!text.isNullOrEmpty() && text.contains(kw, ignoreCase = true)) ||
                (!desc.isNullOrEmpty() && desc.contains(kw, ignoreCase = true))
        }
        if (isExcludedText) return false

        val matchesSubmitText = COUNTER_SUBMIT_KEYWORDS.any { kw ->
            (!text.isNullOrEmpty() && text.contains(kw, ignoreCase = true)) ||
                (!desc.isNullOrEmpty() && desc.contains(kw, ignoreCase = true))
        }
        if (matchesSubmitText) {
            return node.isClickable || node.parent?.isClickable == true ||
                node.className?.toString()?.contains("Button", ignoreCase = true) == true
        }
        if (!viewId.isNullOrEmpty() && COUNTER_SUBMIT_VIEW_ID_KEYWORDS.any { viewId.contains(it, ignoreCase = true) }) {
            return node.isClickable || node.parent?.isClickable == true
        }
        return false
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
        var pencilButtonNode: AccessibilityNodeInfo? = null,
        var counterInputNode: AccessibilityNodeInfo? = null,
        var counterSubmitNode: AccessibilityNodeInfo? = null,
        var hasUnavailableText: Boolean = false,
    )

    companion object {
        private const val TAG = "InDriverA11yService"
        private const val MAX_INDRIVER_NODES = 600
        private const val READ_COOLDOWN_MS = 60L
        private const val SAME_SCREEN_COOLDOWN_MS = 120L
        private const val EVAL_TOAST_COOLDOWN_MS = 2500L
        private const val INDRIVER_CARD_TAP_COOLDOWN_MS = 250L
        private const val INDRIVER_STEP2_WINDOW_MS = 3500L
        private const val COUNTER_OFFER_WINDOW_MS = 6000L
        private const val COUNTER_DUPLICATE_COOLDOWN_MS = 5000L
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
        private val PENCIL_KEYWORDS = listOf(
            "ofrece tu tarifa",
            "ofrecer tarifa",
            "editar tarifa",
            "contraofertar",
            "offer your fare",
            "offer fare",
            "edit fare",
            "tu tarifa",
            "lápiz",
            "lapiz",
            "pencil"
        )
        private val PENCIL_VIEW_ID_KEYWORDS = listOf(
            "pencil",
            "edit_price",
            "price_edit",
            "edit_fare",
            "fare_edit",
            "btn_edit",
            "iv_edit",
            "ic_edit",
            "counter",
            "custom_price",
            "custom_fare",
            "negotiate",
            "bargain"
        )
        private val INPUT_EXCLUDED_ID_KEYWORDS = listOf("search", "comment", "chat", "message", "note")
        private val COUNTER_SUBMIT_KEYWORDS = listOf(
            "enviar",
            "ofrecer",
            "ofertar",
            "send",
            "confirmar",
            "confirm",
            "listo",
            "aplicar",
            "submit"
        )
        private val COUNTER_SUBMIT_VIEW_ID_KEYWORDS = listOf("send", "submit", "confirm_offer", "btn_offer")
        private val COUNTER_EXCLUDED_KEYWORDS = listOf(
            "cancelar",
            "cancel",
            "cerrar",
            "close",
            "rechazar",
            "decline",
            "skip",
            "back",
            "atrás",
            "atras"
        )
    }
}
