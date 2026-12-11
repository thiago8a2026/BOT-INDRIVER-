package com.indriverradar.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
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

    private var activeManualToast: Toast? = null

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

    // Pausa de estabilización y memoria temporal (90 s) de tarjetas abiertas, ofertadas o cerradas
    @Volatile
    private var inDriverStabilizeUntilMs: Long = 0L

    private var inDriverStabilizeJob: Job? = null

    @Volatile
    private var openedCardKey: String? = null

    @Volatile
    private var openedCardAliasKey: String? = null

    @Volatile
    private var openedCardAtMs: Long = 0L

    @Volatile
    private var lastSeenToastScreenHash: Int = 0

    private val seenInDriverCards = ConcurrentHashMap<String, Long>()

    // Estado de contraoferta automática (ícono lápiz -> Ofrece tu tarifa)
    @Volatile
    private var pendingCounterOfferAmount: Int = 0

    @Volatile
    private var pendingCounterPickupKm: Double = 0.0

    @Volatile
    private var pendingCounterTripKm: Double = 0.0

    @Volatile
    private var pendingCounterRatePerKm: Double = 0.0

    @Volatile
    private var pendingCounterMinRequired: Double = 0.0

    @Volatile
    private var pendingCounterHasIntermediateStop: Boolean = false

    @Volatile
    private var pendingCounterOriginalOffer: Int = 0

    @Volatile
    private var pendingCounterMaxQuickChipAmount: Int = 0

    @Volatile
    private var pendingCounterLastValidAmount: Int = 0

    @Volatile
    private var pendingCounterCardKey: String? = null

    @Volatile
    private var pendingCounterCardAliasKey: String? = null

    @Volatile
    private var pendingCounterOfferSignature: String? = null

    @Volatile
    private var pendingCounterOfferUntilMs: Long = 0L

    @Volatile
    private var pendingCounterPencilTappedAtMs: Long = 0L

    @Volatile
    private var pendingCounterPencilAwaitingVerify: Boolean = false

    private var counterSequenceJob: Job? = null

    @Volatile
    private var lastCounterTextSetAtMs: Long = 0L

    @Volatile
    private var lastCounterOfferShotMs: Long = 0L

    @Volatile
    private var lastCounterSubmittedSignature: String? = null

    @Volatile
    private var lastCounterSubmittedAtMs: Long = 0L

    @Volatile
    private var awaitingPostCounterCloseCheck: Boolean = false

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

    @Volatile
    private var lastActiveProfileIdObserved: String? = null

    private var rapidDelayJob: Job? = null

    // Estado temporal aislado para perfil Móvil (sin punteros flotantes, solo accesibilidad)
    private var movilTimeCheckJob: Job? = null

    @Volatile
    private var movilPendingAcceptScreenSig: String? = null

    @Volatile
    private var movilAwaitingTimeUntilMs: Long = 0L

    @Volatile
    private var movilPostAcceptHoldUntilMs: Long = 0L

    @Volatile
    private var movilLastHandledSignature: String? = null

    @Volatile
    private var movilLastShotMs: Long = 0L

    @Volatile
    private var movilAcceptCycleUntilMs: Long = 0L

    // Estado temporal aislado para perfil Pemil (DRIVER TU TAXI BGA)
    private var pemilBurstJob: Job? = null

    @Volatile
    private var pemilBurstInFlight: Boolean = false

    @Volatile
    private var pemilHighPriorityArmedUntilMs: Long = 0L

    @Volatile
    private var pemilPostCaptureHoldUntilMs: Long = 0L

    @Volatile
    private var pemilLastSignature: String? = null

    @Volatile
    private var pemilLastShotMs: Long = 0L

    @Volatile
    private var pemilLockoutUntilMs: Long = 0L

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
        pendingClickJob?.cancel()
        pendingClickJob = null
        inDriverStabilizeJob?.cancel()
        inDriverStabilizeJob = null
        pemilBurstJob?.cancel()
        pemilBurstJob = null
        clearPendingCounterOffer(cancelJob = true)

        armedInDriverDetailUntilMs = 0L
        armedInDriverOffer = null
        inDriverStabilizeUntilMs = 0L
        inDriverUnavailableLockUntilMs = 0L
        openedCardKey = null
        openedCardAliasKey = null
        openedCardAtMs = 0L
        lastStep1ScreenHash = 0
        lastScreenHash = 0
        lastAuditScreenHash = 0
        lastSeenToastScreenHash = 0
        awaitingPostCounterCloseCheck = false

        rapidDelayJob?.cancel()
        rapidDelayJob = null
        rapidDispatchInFlight = false
        rapidDispatchStartedAtMs = 0L
        highPriorityArmedUntilMs = 0L
        postCaptureHoldUntilMs = 0L
        unavailableLockUntilMs = 0L
        lastRapidSignature = null
        lastAlertFingerprint = null

        cancelMovilPendingAccept()
        movilAwaitingTimeUntilMs = 0L
        movilPostAcceptHoldUntilMs = 0L
        movilLastHandledSignature = null
        movilLastShotMs = 0L
        movilAcceptCycleUntilMs = 0L

        pemilBurstInFlight = false
        pemilHighPriorityArmedUntilMs = 0L
        pemilPostCaptureHoldUntilMs = 0L
        pemilLastSignature = null
        pemilLastShotMs = 0L
        pemilLockoutUntilMs = 0L
        FloatingBubbleService.setAutomationPassThrough(false)
    }

    private fun handleInDriverEvent(event: AccessibilityEvent, settings: BotSettings) {
        val isWindowStateChange = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val eventPackage = event.packageName?.toString()
        processCurrentInDriverWindow(
            settings = settings,
            isWindowStateChange = isWindowStateChange,
            eventPackage = eventPackage
        )
    }

    private fun processCurrentInDriverWindow(
        settings: BotSettings,
        isWindowStateChange: Boolean,
        eventPackage: String? = null,
    ) {
        if (!settings.maxPickupKm.isFinite() ||
            settings.maxPickupKm < 0.0 ||
            settings.maxDelayMs < settings.minDelayMs
        ) {
            return
        }

        val now = System.currentTimeMillis()
        if (now < inDriverUnavailableLockUntilMs) return
        if (now < inDriverStabilizeUntilMs) return

        val isStep2Armed = now < armedInDriverDetailUntilMs
        if (!isWindowStateChange && !isStep2Armed && (now - lastReadTimestampMs) < READ_COOLDOWN_MS) {
            return
        }

        val root = rootInActiveWindow ?: return
        val activePackage = (eventPackage ?: root.packageName?.toString()) ?: return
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
        if (!settings.ratePer1Km.isFinite() || settings.ratePer1Km <= 0.0) {
            clearPendingCounterOffer(cancelJob = true)
            val parsedZeroRate = OfferParser.extractAndNormalize(allTexts)
            val recKm = parsedZeroRate?.pickupKm ?: 0.0
            val tripKm = if (parsedZeroRate != null && !parsedZeroRate.isPickupOnlyPreview) parsedZeroRate.tripKm else 0.0
            val sinTarifaLine = "Rec:${OfferParser.formatKmPublic(recKm)}km | A->B:${OfferParser.formatKmPublic(tripKm)}km | Rate:0 | Cnt:0 | SIN_TARIFA_KM"
            if (screenHash != lastAuditScreenHash) {
                lastAuditScreenHash = screenHash
                Log.w(TAG, sinTarifaLine)
                showLiveEvalToastIfDue(now = now, screenHash = screenHash, debugLine = sinTarifaLine, force = true)
                reportAsync { BotConfig.updateLastOfferSummary(sinTarifaLine) }
            }
            return
        }

        val antiBounceMs = settings.minDelayMs.coerceIn(
            BotConfig.MIN_RAPID_COOLDOWN_MS,
            BotConfig.MAX_RAPID_COOLDOWN_MS
        )
        val tapDurationMs = settings.rapidGestureDurationMs.coerceIn(
            BotConfig.MIN_RAPID_GESTURE_DURATION_MS,
            BotConfig.MAX_RAPID_GESTURE_DURATION_MS
        )

        if (counterSequenceJob?.isActive == true) {
            return
        }

        if (pendingCounterOfferAmount > 0 && now < pendingCounterOfferUntilMs) {
            if (handlePendingCounterOfferStep(now, scanMeta, tapDurationMs)) {
                return
            }
        } else if (pendingCounterOfferAmount > 0 && now >= pendingCounterOfferUntilMs) {
            clearPendingCounterOffer()
        }

        // ETAPA 1 + 2 + 3 + 4 por tarjeta de sábana
        val cards = OfferParser.extractCardsFromSnapshot(rootSnapshot, settings)
        if (cards.isNotEmpty() && screenHash != lastAuditScreenHash) {
            lastAuditScreenHash = screenHash
            val preview = OfferParser.selectBestCard(cards)
                ?: OfferParser.selectBestCounterOfferCard(cards)
                ?: OfferParser.selectBestPreviewCard(cards)
                ?: cards.maxByOrNull { it.offer.ratePerKm }
            if (preview != null) {
                showLiveEvalToastIfDue(
                    now = now,
                    screenHash = screenHash,
                    debugLine = OfferParser.formatDebugSummary(preview.offer, preview.evaluation)
                )
            }
            reportAsync {
                for (card in cards) {
                    Log.i(TAG, OfferParser.formatDebugSummary(card.offer, card.evaluation))
                }
            }
        }

        // FILTRO 2 — TARJETA / VISTA DE OFERTA ABIERTA ("Ofrece tu tarifa" / "Aceptar por COL$ ...")
        // Se activa tanto en modo ocupado (tras abrir tarjeta) como en línea (entrada directa de servicio)
        val counterOfferViewOpen = hasCounterOfferViewOpen(scanMeta, cards.size)
        val hasExplicitDetailUI = counterOfferViewOpen ||
            scanMeta.closeButtonNode != null ||
            scanMeta.closeButtonBounds != null
        val singleSheetPreviewOnly = cards.size == 1 && cards[0].offer.isPickupOnlyPreview
        val isDetailCandidate = counterOfferViewOpen ||
            (cards.size <= 1 && (
                hasExplicitDetailUI ||
                    (scanMeta.acceptButtonNode != null && !singleSheetPreviewOnly) ||
                    (isStep2Armed && (isWindowStateChange || screenHash != lastStep1ScreenHash))
                )) ||
            (isStep2Armed && hasExplicitDetailUI)

        if (isDetailCandidate) {
            // Si venimos de enviar una contraoferta y ya pasó la espera de registro en la misma tarjeta, cerrarla y seguir
            if (awaitingPostCounterCloseCheck &&
                (now - lastCounterSubmittedAtMs) >= COUNTER_SENT_WAIT_MS &&
                (scanMeta.closeButtonNode != null || scanMeta.quickOfferChips.isNotEmpty() || scanMeta.pencilButtonNode != null)
            ) {
                val offeredDetail = OfferParser.extractAndNormalize(allTexts) ?: cards.firstOrNull()?.offer
                awaitingPostCounterCloseCheck = false
                val recKm = offeredDetail?.pickupKm ?: 0.0
                val tripKm = if (offeredDetail != null && !offeredDetail.isPickupOnlyPreview) offeredDetail.tripKm else 0.0
                closeDetailCardAndStabilize(
                    now = now,
                    reasonLine = "Rec:${OfferParser.formatKmPublic(recKm)}km | A->B:${OfferParser.formatKmPublic(tripKm)}km | Rate:${OfferParser.formatRatePublic(settings.ratePer1Km)} | Cnt:0 | SKIP_SEEN",
                    scanMeta = scanMeta,
                    detailOffer = offeredDetail,
                    liveTexts = allTexts,
                    tapDurationMs = tapDurationMs
                )
                return
            }

            val fullScreenOffer = OfferParser.extractAndNormalize(allTexts)
            val cardOffer = cards.firstOrNull()?.offer
            val detailOffer = when {
                fullScreenOffer != null && !fullScreenOffer.isPickupOnlyPreview && fullScreenOffer.tripKm > 0.0 -> fullScreenOffer
                cardOffer != null && !cardOffer.isPickupOnlyPreview && cardOffer.tripKm > 0.0 -> cardOffer
                else -> fullScreenOffer ?: cardOffer
            }
            val candidateOffer = detailOffer ?: if (isStep2Armed) armedInDriverOffer else null

            // Si no cargó tripKm (ej. "~0 metro" o sin A->B explícita)
            if (candidateOffer == null || candidateOffer.isPickupOnlyPreview || candidateOffer.tripKm <= 0.0) {
                if (openedCardAtMs > 0L &&
                    (now - openedCardAtMs) < (CARD_OPEN_STABILIZE_DELAY_MS + SIN_AB_LOAD_GRACE_MS)
                ) {
                    scheduleStabilizedRescan(SIN_AB_LOAD_GRACE_MS)
                    return
                }
                if (!hasExplicitDetailUI && !isStep2Armed) {
                    return
                }

                val fallbackPickupKm = candidateOffer?.pickupKm ?: armedInDriverOffer?.pickupKm ?: 0.0
                if (fallbackPickupKm > settings.maxPickupKm + 1e-6) {
                    closeDetailCardAndStabilize(
                        now = now,
                        reasonLine = "Rec:${OfferParser.formatKmPublic(fallbackPickupKm)}km | A->B:0.0km | Rate:${OfferParser.formatRatePublic(settings.ratePer1Km)} | Cnt:0 | SKIP_PICKUP",
                        scanMeta = scanMeta,
                        detailOffer = candidateOffer,
                        liveTexts = allTexts,
                        tapDurationMs = tapDurationMs
                    )
                    return
                }
                if (settings.rejectIntermediateStops &&
                    (candidateOffer?.hasIntermediateStop == true || OfferParser.detectIntermediateStop(allTexts))
                ) {
                    closeDetailCardAndStabilize(
                        now = now,
                        reasonLine = "Rec:${OfferParser.formatKmPublic(fallbackPickupKm)}km | A->B:0.0km | Rate:${OfferParser.formatRatePublic(settings.ratePer1Km)} | Cnt:0 | SKIP_STOP",
                        scanMeta = scanMeta,
                        detailOffer = candidateOffer,
                        liveTexts = allTexts,
                        tapDurationMs = tapDurationMs
                    )
                    return
                }

                // Si la contraoferta está activa y la vista de contraoferta ya está abierta, usar respaldo y abrir secuencia
                if (settings.counterOfferEnabled && counterOfferViewOpen) {
                    launchFallbackCounterOfferWithoutTripKm(
                        pickupKm = fallbackPickupKm,
                        candidateOffer = candidateOffer,
                        settings = settings,
                        now = now,
                        screenHash = screenHash,
                        antiBounceMs = antiBounceMs,
                        tapDurationMs = tapDurationMs,
                        liveScreenTexts = allTexts,
                        scanMeta = scanMeta
                    )
                    return
                }

                val sinAbLine = "Rec:${OfferParser.formatKmPublic(fallbackPickupKm)}km | A->B:0.0km | Rate:${OfferParser.formatRatePublic(settings.ratePer1Km)} | Cnt:0 | SIN_AB"
                closeDetailCardAndStabilize(
                    now = now,
                    reasonLine = sinAbLine,
                    scanMeta = scanMeta,
                    detailOffer = candidateOffer,
                    liveTexts = allTexts,
                    tapDurationMs = tapDurationMs
                )
                return
            }

            if ((now - lastInDriverAcceptShotMs) < antiBounceMs) return

            executeInDriverDecision(
                offer = candidateOffer,
                settings = settings,
                now = now,
                screenHash = screenHash,
                antiBounceMs = antiBounceMs,
                tapDurationMs = tapDurationMs,
                liveScreenTexts = allTexts,
                acceptNode = scanMeta.acceptButtonNode,
                pencilOrCardNode = scanMeta.pencilButtonNode,
                step1CardNode = null,
                allowFallbackCoords = isStep2Armed && armedInDriverOffer != null,
                scanMeta = scanMeta
            )
            return
        }

        // FILTRO 1 — EN LA SÁBANA ("Solicitudes de viaje", sin abrir tarjeta si recogida supera recogidaMaximaKm o ya fue vista/ofertada en últimos 90s)
        awaitingPostCounterCloseCheck = false
        if (cards.isEmpty()) return

        if (screenHash == lastScreenHash &&
            (now - lastProcessedTimestampMs) < SAME_SCREEN_COOLDOWN_MS
        ) {
            return
        }
        lastScreenHash = screenHash

        val seenKeys = pruneAndGetActiveSeenKeys(now)
        val seenSkippedCards = cards.filter { isCardAlreadySeen(it, seenKeys) }
        val eligibleCards = cards.filterNot { isCardAlreadySeen(it, seenKeys) }
        if (eligibleCards.isEmpty()) {
            if (seenSkippedCards.isNotEmpty() && screenHash != lastSeenToastScreenHash) {
                lastSeenToastScreenHash = screenHash
                val skipSeenMsg = "SKIP_SEEN • ${seenSkippedCards.size} solicitud(es) reciente(s) (90s)"
                Log.i(TAG, skipSeenMsg)
                showLiveEvalToastIfDue(now = now, screenHash = screenHash, debugLine = skipSeenMsg, force = false)
                reportAsync { BotConfig.updateLastOfferSummary(skipSeenMsg) }
            }
            return
        }

        val bestCard = OfferParser.selectBestCard(eligibleCards)
        val bestCounterCard = if (bestCard == null && settings.counterOfferEnabled) {
            OfferParser.selectBestCounterOfferCard(eligibleCards)
        } else {
            null
        }
        val bestPreviewCard = if (bestCard == null && bestCounterCard == null) {
            OfferParser.selectBestPreviewCard(eligibleCards)
        } else {
            null
        }
        val selectedCard = bestCard ?: bestCounterCard ?: bestPreviewCard ?: eligibleCards.maxByOrNull { it.offer.ratePerKm } ?: return
        val cardNode = nodeMap[selectedCard.nodeId]
        val selectedAliasKey = buildStableCardAliasKey(selectedCard.cardKey, selectedCard.offer)

        if (selectedCard.evaluation.action == OfferAction.REJECT) {
            executeInDriverDecision(
                offer = selectedCard.offer,
                settings = settings,
                now = now,
                screenHash = screenHash,
                antiBounceMs = antiBounceMs,
                tapDurationMs = tapDurationMs,
                liveScreenTexts = allTexts,
                acceptNode = null,
                pencilOrCardNode = null,
                step1CardNode = null,
                allowFallbackCoords = false,
                scanMeta = scanMeta
            )
            return
        }

        if (cardNode == null) return

        if (selectedCard.evaluation.action == OfferAction.OPEN_PREVIEW) {
            if ((now - lastInDriverCardTapMs) < INDRIVER_CARD_TAP_COOLDOWN_MS) return
            if (selectedCard.offer.signature == lastOfferSignature &&
                (now - lastProcessedTimestampMs) < DUPLICATE_COOLDOWN_MS
            ) {
                return
            }
            openedCardKey = selectedCard.cardKey
            openedCardAliasKey = selectedAliasKey
            openedCardAtMs = now
            executeInDriverDecision(
                offer = selectedCard.offer,
                settings = settings,
                now = now,
                screenHash = screenHash,
                antiBounceMs = antiBounceMs,
                tapDurationMs = tapDurationMs,
                liveScreenTexts = allTexts,
                acceptNode = null,
                pencilOrCardNode = null,
                step1CardNode = cardNode,
                allowFallbackCoords = false,
                scanMeta = scanMeta
            )
            return
        }

        if (selectedCard.evaluation.action == OfferAction.COUNTER_OFFER) {
            if ((now - lastInDriverCardTapMs) < INDRIVER_CARD_TAP_COOLDOWN_MS) return
            if (selectedCard.offer.signature == lastOfferSignature &&
                (now - lastProcessedTimestampMs) < DUPLICATE_COOLDOWN_MS
            ) {
                return
            }
            openedCardKey = selectedCard.cardKey
            openedCardAliasKey = selectedAliasKey
            openedCardAtMs = now
            executeInDriverDecision(
                offer = selectedCard.offer,
                settings = settings,
                now = now,
                screenHash = screenHash,
                antiBounceMs = antiBounceMs,
                tapDurationMs = tapDurationMs,
                liveScreenTexts = allTexts,
                acceptNode = null,
                pencilOrCardNode = null,
                step1CardNode = cardNode,
                allowFallbackCoords = false,
                scanMeta = scanMeta
            )
            return
        }

        clearPendingCounterOffer()
        val inlineAcceptNode = findAcceptButtonInSubtree(cardNode)
        if (inlineAcceptNode != null) {
            if ((now - lastInDriverAcceptShotMs) < antiBounceMs) return
            if (selectedCard.offer.signature == lastOfferSignature &&
                (now - lastProcessedTimestampMs) < DUPLICATE_COOLDOWN_MS
            ) {
                return
            }
            executeInDriverDecision(
                offer = selectedCard.offer,
                settings = settings,
                now = now,
                screenHash = screenHash,
                antiBounceMs = antiBounceMs,
                tapDurationMs = tapDurationMs,
                liveScreenTexts = allTexts,
                acceptNode = inlineAcceptNode,
                pencilOrCardNode = null,
                step1CardNode = null,
                allowFallbackCoords = false,
                scanMeta = scanMeta
            )
            return
        }

        if ((now - lastInDriverCardTapMs) < INDRIVER_CARD_TAP_COOLDOWN_MS) return
        if (selectedCard.offer.signature == lastOfferSignature &&
            (now - lastProcessedTimestampMs) < DUPLICATE_COOLDOWN_MS
        ) {
            return
        }

        openedCardKey = selectedCard.cardKey
        openedCardAliasKey = selectedAliasKey
        openedCardAtMs = now
        executeInDriverDecision(
            offer = selectedCard.offer,
            settings = settings,
            now = now,
            screenHash = screenHash,
            antiBounceMs = antiBounceMs,
            tapDurationMs = tapDurationMs,
            liveScreenTexts = allTexts,
            acceptNode = null,
            pencilOrCardNode = null,
            step1CardNode = cardNode,
            allowFallbackCoords = false,
            scanMeta = scanMeta
        )
    }

    private fun activateInDriverLockout(now: Long) {
        inDriverUnavailableLockUntilMs = now + BotConfig.INDRIVER_UNAVAILABLE_LOCKOUT_MS
        armedInDriverDetailUntilMs = 0L
        armedInDriverOffer = null
        inDriverStabilizeUntilMs = 0L
        inDriverStabilizeJob?.cancel()
        openedCardKey = null
        openedCardAliasKey = null
        openedCardAtMs = 0L
        clearPendingCounterOffer()
        pendingClickJob?.cancel()
        reportAsync {
            BotConfig.updateLastOfferSummary(
                "inDriver NO DISPONIBLE • Bloqueo ${BotConfig.INDRIVER_UNAVAILABLE_LOCKOUT_MS}ms"
            )
            Log.w(TAG, "Estado NO DISPONIBLE en inDriver. Bloqueo ${BotConfig.INDRIVER_UNAVAILABLE_LOCKOUT_MS}ms")
        }
    }

    private fun pruneAndGetActiveSeenKeys(now: Long): Set<String> {
        val active = HashSet<String>()
        val it = seenInDriverCards.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value <= now) {
                it.remove()
            } else {
                active.add(entry.key)
            }
        }
        return active
    }

    private fun extractDescriptorsFromCardKey(cardKey: String): String {
        if (cardKey.isEmpty()) return ""
        val firstSep = cardKey.indexOf('_')
        if (firstSep < 0) return ""
        val secondSep = cardKey.indexOf('_', firstSep + 1)
        if (secondSep < 0 || secondSep + 1 >= cardKey.length) return ""
        return cardKey.substring(secondSep + 1)
    }

    private fun buildStableCardAliasKey(cardKey: String, offer: ParsedOffer?): String {
        val descriptors = extractDescriptorsFromCardKey(cardKey)
        if (descriptors.length >= 2 && offer != null) {
            return "desc_${offer.fare.roundToInt()}_$descriptors"
        }
        return ""
    }

    private fun isCardAlreadySeen(card: ScannedOfferCard, seenKeys: Set<String>): Boolean {
        if (card.cardKey.isNotEmpty() && card.cardKey in seenKeys) return true
        val alias = buildStableCardAliasKey(card.cardKey, card.offer)
        return alias.isNotEmpty() && alias in seenKeys
    }

    private fun recordCardSeen(
        expiryMs: Long,
        vararg keys: String?,
    ) {
        for (key in keys) {
            val clean = key?.trim().orEmpty()
            if (clean.isNotEmpty()) {
                val prev = seenInDriverCards[clean] ?: 0L
                if (expiryMs > prev) {
                    seenInDriverCards[clean] = expiryMs
                }
            }
        }
    }

    private fun markCurrentOpenedCardSeen(
        now: Long,
        detailOffer: ParsedOffer?,
        liveTexts: List<String>,
        ttlMs: Long = SEEN_CARD_TTL_MS,
    ) {
        val expiry = now + ttlMs
        val detailKey = if (detailOffer != null) {
            OfferParser.buildCardFingerprint(detailOffer, liveTexts)
        } else {
            ""
        }
        val detailAlias = buildStableCardAliasKey(detailKey, detailOffer)
        recordCardSeen(
            expiryMs = expiry,
            openedCardKey,
            openedCardAliasKey,
            pendingCounterCardKey,
            pendingCounterCardAliasKey,
            detailKey,
            detailAlias
        )
    }

    private fun scheduleStabilizedRescan(delayMs: Long) {
        inDriverStabilizeJob?.cancel()
        inDriverStabilizeJob = serviceScope.launch {
            delay(delayMs)
            if (!serviceActive || !LicenseSessionGuard.isOperationAuthorized()) return@launch
            val settings = BotConfig.getSettings(this@InDriverAccessibilityService)
            if (!settings.botEnabled || settings.activeProfile != BotProfile.INDRIVER) return@launch
            processCurrentInDriverWindow(settings = settings, isWindowStateChange = false)
        }
    }

    private fun closeDetailCardAndStabilize(
        now: Long,
        reasonLine: String,
        scanMeta: InDriverTreeScanMeta,
        detailOffer: ParsedOffer?,
        liveTexts: List<String>,
        tapDurationMs: Long,
    ) {
        markCurrentOpenedCardSeen(now, detailOffer, liveTexts)
        armedInDriverDetailUntilMs = 0L
        armedInDriverOffer = null
        openedCardKey = null
        openedCardAliasKey = null
        openedCardAtMs = 0L
        clearPendingCounterOffer(cancelJob = true)

        Log.i(TAG, reasonLine)
        showLiveEvalToastIfDue(
            now = now,
            screenHash = liveTexts.hashCode(),
            debugLine = reasonLine,
            force = true
        )
        reportAsync {
            BotConfig.updateLastOfferSummary(reasonLine)
        }

        val closeNode = scanMeta.closeButtonNode
        val closed = if (closeNode != null) {
            clickNodeOrBounds(closeNode, tapDurationMs)
        } else {
            false
        }
        if (!closed && (scanMeta.closeButtonBounds != null || scanMeta.acceptButtonNode != null || scanMeta.quickOfferChips.isNotEmpty() || scanMeta.pencilButtonNode != null || scanMeta.counterInputNode != null)) {
            runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
        }

        inDriverStabilizeUntilMs = System.currentTimeMillis() + CARD_CLOSE_STABILIZE_DELAY_MS
        scheduleStabilizedRescan(CARD_CLOSE_STABILIZE_DELAY_MS)
    }

    /**
     * Reevalúa Etapas 1->2->3->4 en el punto único de ejecución usando la tarifa y paradas vivas en pantalla.
     */
    private fun verifyAndEvaluateOffer(
        offer: ParsedOffer,
        settings: BotSettings,
        liveScreenTexts: List<String>,
    ): OfferEvaluation {
        val liveFare = OfferParser.extractFareFromTexts(liveScreenTexts)
        val effectiveFare = if (liveFare != null && liveFare < offer.fare) liveFare else offer.fare
        val hasStop = offer.hasIntermediateStop || OfferParser.detectIntermediateStop(liveScreenTexts)
        val totalKm = offer.pickupKm + offer.tripKm
        val pickupMeters = (offer.pickupKm * 1000.0).roundToInt()
        val tripMeters = (offer.tripKm * 1000.0).roundToInt()
        val normalized = offer.copy(
            pickupKm = offer.pickupKm,
            tripKm = offer.tripKm,
            totalKm = totalKm,
            pickupMeters = pickupMeters,
            tripMeters = tripMeters,
            totalMeters = pickupMeters + tripMeters,
            fare = effectiveFare,
            ratePerKm = if (!offer.isPickupOnlyPreview && offer.tripKm > 0.0) {
                effectiveFare / offer.tripKm
            } else if (offer.pickupKm > 0.0) {
                effectiveFare / offer.pickupKm
            } else {
                0.0
            },
            hasIntermediateStop = hasStop
        )
        return OfferParser.evaluate(normalized, settings)
    }

    /**
     * ETAPA 4 — EJECUCIÓN ÚNICA:
     * Único punto autorizado para abrir tarjeta, ejecutar ACCEPT, iniciar COUNTER con lápiz o registrar SKIP.
     */
    private fun executeInDriverDecision(
        offer: ParsedOffer,
        settings: BotSettings,
        now: Long,
        screenHash: Int,
        antiBounceMs: Long,
        tapDurationMs: Long,
        liveScreenTexts: List<String>,
        acceptNode: AccessibilityNodeInfo?,
        pencilOrCardNode: AccessibilityNodeInfo?,
        step1CardNode: AccessibilityNodeInfo?,
        allowFallbackCoords: Boolean,
        scanMeta: InDriverTreeScanMeta,
    ): Boolean {
        val evaluation = verifyAndEvaluateOffer(offer, settings, liveScreenTexts)
        val verifiedOffer = evaluation.offer
        val minRequired = evaluation.requiredFare
        val debugLine = OfferParser.formatDebugSummary(verifiedOffer, evaluation)

        Log.i(TAG, debugLine)

        when (evaluation.action) {
            OfferAction.REJECT -> {
                val hasDetailUI = scanMeta.closeButtonNode != null ||
                    scanMeta.closeButtonBounds != null ||
                    scanMeta.quickOfferChips.isNotEmpty() ||
                    scanMeta.pencilButtonNode != null ||
                    scanMeta.counterInputNode != null ||
                    (armedInDriverDetailUntilMs > now && scanMeta.acceptButtonNode != null)
                if (step1CardNode == null && hasDetailUI) {
                    closeDetailCardAndStabilize(
                        now = now,
                        reasonLine = debugLine,
                        scanMeta = scanMeta,
                        detailOffer = verifiedOffer,
                        liveTexts = liveScreenTexts,
                        tapDurationMs = tapDurationMs
                    )
                    return false
                }
                armedInDriverDetailUntilMs = 0L
                armedInDriverOffer = null
                showLiveEvalToastIfDue(
                    now = now,
                    screenHash = screenHash,
                    debugLine = debugLine,
                    force = false
                )
                reportAsync {
                    BotConfig.updateLastOfferSummary(debugLine)
                }
                return false
            }

            OfferAction.OPEN_PREVIEW -> {
                if (step1CardNode == null) {
                    return false
                }
                showLiveEvalToastIfDue(
                    now = now,
                    screenHash = screenHash,
                    debugLine = debugLine,
                    force = false
                )
                lastInDriverCardTapMs = now
                lastOfferSignature = verifiedOffer.signature
                lastProcessedTimestampMs = now
                lastStep1ScreenHash = screenHash
                armedInDriverDetailUntilMs = now + INDRIVER_STEP2_WINDOW_MS
                armedInDriverOffer = null
                reportAsync {
                    BotConfig.updateLastOfferSummary("Abriendo vista previa • $debugLine")
                }
                if (!clickNodeOrBounds(step1CardNode, tapDurationMs)) {
                    armedInDriverDetailUntilMs = 0L
                    openedCardKey = null
                    openedCardAliasKey = null
                    openedCardAtMs = 0L
                    return false
                }
                recordCardSeen(now + SEEN_CARD_TTL_MS, openedCardKey, openedCardAliasKey)
                inDriverStabilizeUntilMs = System.currentTimeMillis() + CARD_OPEN_STABILIZE_DELAY_MS
                scheduleStabilizedRescan(CARD_OPEN_STABILIZE_DELAY_MS)
                return true
            }

            OfferAction.COUNTER_OFFER -> {
                val tapCardInstead = step1CardNode != null
                val counterViewOpen = hasCounterOfferViewOpen(scanMeta, cardCount = if (tapCardInstead) 2 else 1)
                val counterAmount = evaluation.counterOfferAmount
                showLiveEvalToastIfDue(
                    now = now,
                    screenHash = screenHash,
                    debugLine = debugLine,
                    force = true
                )
                if (!settings.counterOfferEnabled ||
                    verifiedOffer.fare >= minRequired ||
                    counterAmount == null
                ) {
                    return false
                }

                // Paso 1 (sábana): SOLO abrir la tarjeta; jamás disparar secuencia flechita/lápiz aquí
                if (tapCardInstead) {
                    if ((now - lastInDriverCardTapMs) < INDRIVER_CARD_TAP_COOLDOWN_MS) return false
                    armedInDriverDetailUntilMs = now + INDRIVER_STEP2_WINDOW_MS
                    armedInDriverOffer = verifiedOffer
                    lastInDriverCardTapMs = now
                    lastStep1ScreenHash = screenHash
                    lastOfferSignature = verifiedOffer.signature
                    lastProcessedTimestampMs = now
                    clearPendingCounterOffer(cancelJob = true)
                    if (clickNodeOrBounds(step1CardNode!!, tapDurationMs)) {
                        recordCardSeen(now + SEEN_CARD_TTL_MS, openedCardKey, openedCardAliasKey)
                        inDriverStabilizeUntilMs = System.currentTimeMillis() + CARD_OPEN_STABILIZE_DELAY_MS
                        scheduleStabilizedRescan(CARD_OPEN_STABILIZE_DELAY_MS)
                        reportAsync {
                            BotConfig.updateLastOfferSummary("Abriendo tarjeta • $debugLine")
                        }
                        return true
                    }
                    armedInDriverDetailUntilMs = 0L
                    armedInDriverOffer = null
                    openedCardKey = null
                    openedCardAliasKey = null
                    openedCardAtMs = 0L
                    return false
                }

                // Paso 2 / en línea: activar ÚNICAMENTE si la vista de contraoferta está abierta
                if (!counterViewOpen || verifiedOffer.isPickupOnlyPreview) {
                    return false
                }

                armedInDriverDetailUntilMs = 0L
                armedInDriverOffer = null
                if ((now - lastCounterOfferShotMs) < antiBounceMs) return false
                if (verifiedOffer.signature == lastCounterSubmittedSignature &&
                    (now - lastCounterSubmittedAtMs) < COUNTER_DUPLICATE_COOLDOWN_MS
                ) {
                    return false
                }

                lastStep1ScreenHash = screenHash
                lastOfferSignature = verifiedOffer.signature
                lastProcessedTimestampMs = now

                pendingCounterOfferAmount = counterAmount
                pendingCounterPickupKm = verifiedOffer.pickupKm
                pendingCounterTripKm = verifiedOffer.tripKm
                pendingCounterRatePerKm = settings.ratePer1Km
                pendingCounterMinRequired = minRequired
                pendingCounterHasIntermediateStop = verifiedOffer.hasIntermediateStop
                pendingCounterOriginalOffer = verifiedOffer.fare.roundToInt()
                pendingCounterMaxQuickChipAmount = maxOf(
                    pendingCounterMaxQuickChipAmount,
                    extractMaxQuickChipAmount(scanMeta)
                )
                pendingCounterLastValidAmount = 0
                pendingCounterCardKey = openedCardKey
                pendingCounterCardAliasKey = openedCardAliasKey
                pendingCounterOfferSignature = verifiedOffer.signature
                pendingCounterOfferUntilMs = now + COUNTER_OFFER_WINDOW_MS
                pendingCounterPencilTappedAtMs = 0L
                pendingCounterPencilAwaitingVerify = false
                lastCounterTextSetAtMs = 0L

                launchCounterOfferSequence(
                    settings = settings,
                    initialPencilNode = pencilOrCardNode,
                    initialMeta = scanMeta,
                    initialTexts = liveScreenTexts,
                    counterAmount = counterAmount,
                    tapDurationMs = tapDurationMs,
                    debugLine = debugLine
                )
                return true
            }

            OfferAction.ACCEPT -> {
                // Guardia física estricta: jamás aceptar sin trayecto, fuera de recogida máxima en km, por debajo de minRequired ni con parada rechazada
                if (verifiedOffer.isPickupOnlyPreview ||
                    verifiedOffer.tripKm <= 0.0 ||
                    verifiedOffer.pickupKm > settings.maxPickupKm + 1e-6 ||
                    (verifiedOffer.hasIntermediateStop && settings.rejectIntermediateStops) ||
                    verifiedOffer.fare < minRequired
                ) {
                    armedInDriverDetailUntilMs = 0L
                    armedInDriverOffer = null
                    Log.w(TAG, "BLOQUEADO ACCEPT: $debugLine")
                    return false
                }

                showLiveEvalToastIfDue(
                    now = now,
                    screenHash = screenHash,
                    debugLine = debugLine,
                    force = true
                )

                // Paso 1: abrir tarjeta hacia pantalla de detalle
                if (acceptNode == null && step1CardNode != null && !allowFallbackCoords) {
                    lastInDriverCardTapMs = now
                    lastOfferSignature = verifiedOffer.signature
                    lastProcessedTimestampMs = now
                    lastStep1ScreenHash = screenHash
                    armedInDriverDetailUntilMs = now + INDRIVER_STEP2_WINDOW_MS
                    armedInDriverOffer = verifiedOffer
                    reportAsync {
                        BotConfig.updateLastOfferSummary("Abriendo tarjeta • $debugLine")
                    }
                    if (!clickNodeOrBounds(step1CardNode, tapDurationMs)) {
                        armedInDriverDetailUntilMs = 0L
                        armedInDriverOffer = null
                        openedCardKey = null
                        openedCardAliasKey = null
                        openedCardAtMs = 0L
                        return false
                    }
                    recordCardSeen(now + SEEN_CARD_TTL_MS, openedCardKey, openedCardAliasKey)
                    inDriverStabilizeUntilMs = System.currentTimeMillis() + CARD_OPEN_STABILIZE_DELAY_MS
                    scheduleStabilizedRescan(CARD_OPEN_STABILIZE_DELAY_MS)
                    return true
                }

                // Paso 2 o Aceptar inline directo
                lastInDriverAcceptShotMs = now
                lastProcessedTimestampMs = now
                lastScreenHash = screenHash
                lastOfferSignature = verifiedOffer.signature
                armedInDriverDetailUntilMs = 0L
                armedInDriverOffer = null

                if (acceptNode != null) {
                    val clicked = runCatching { RapidFireEngine.tryClickNodeOrAncestor(acceptNode) }.getOrDefault(false)
                    if (clicked) {
                        markCurrentOpenedCardSeen(now, verifiedOffer, liveScreenTexts)
                        openedCardKey = null
                        openedCardAliasKey = null
                        openedCardAtMs = 0L
                        reportAsync {
                            val count = BotConfig.incrementAcceptedCount()
                            BotConfig.updateLastOfferSummary("$debugLine • Total: $count")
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
                                markCurrentOpenedCardSeen(System.currentTimeMillis(), verifiedOffer, liveScreenTexts)
                                openedCardKey = null
                                openedCardAliasKey = null
                                openedCardAtMs = 0L
                                reportAsync {
                                    val count = BotConfig.incrementAcceptedCount()
                                    BotConfig.updateLastOfferSummary("$debugLine • Total: $count")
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
                            markCurrentOpenedCardSeen(System.currentTimeMillis(), verifiedOffer, liveScreenTexts)
                            openedCardKey = null
                            openedCardAliasKey = null
                            openedCardAtMs = 0L
                            reportAsync {
                                val count = BotConfig.incrementAcceptedCount()
                                BotConfig.updateLastOfferSummary("$debugLine • Total: $count")
                            }
                        }
                    }
                }
                return false
            }
        }
    }

    private fun showLiveEvalToastIfDue(
        now: Long,
        screenHash: Int,
        debugLine: String,
        force: Boolean = false,
    ) {
        if (!force && (screenHash == lastEvalToastScreenHash || (now - lastEvalToastMs) < EVAL_TOAST_COOLDOWN_MS)) {
            return
        }
        lastEvalToastMs = now
        lastEvalToastScreenHash = screenHash
        mainHandler.post {
            Toast.makeText(applicationContext, debugLine, Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchFallbackCounterOfferWithoutTripKm(
        pickupKm: Double,
        candidateOffer: ParsedOffer?,
        settings: BotSettings,
        now: Long,
        screenHash: Int,
        antiBounceMs: Long,
        tapDurationMs: Long,
        liveScreenTexts: List<String>,
        scanMeta: InDriverTreeScanMeta,
    ) {
        if ((now - lastCounterOfferShotMs) < antiBounceMs) return

        val liveFare = OfferParser.extractFareFromTexts(liveScreenTexts)
        val fare = when {
            liveFare != null && liveFare > 0.0 -> liveFare
            candidateOffer != null && candidateOffer.fare > 0.0 -> candidateOffer.fare
            else -> 0.0
        }
        val sig = "fb_${(pickupKm * 1000.0).roundToInt()}_${fare.roundToInt()}_${liveScreenTexts.size}"
        if (sig == lastCounterSubmittedSignature && (now - lastCounterSubmittedAtMs) < COUNTER_DUPLICATE_COOLDOWN_MS) {
            return
        }

        val floorFare = settings.serviceFloorFare.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val fallbackKm = settings.inDriverFallbackTripKm.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val hasStop = candidateOffer?.hasIntermediateStop == true
        val configuredFallbackMin = if (fallbackKm > 0.0) {
            OfferParser.calculateRequiredFare(
                tripKm = fallbackKm,
                hasIntermediateStop = hasStop,
                settings = settings
            )
        } else {
            floorFare
        }
        val maxQuickChip = extractMaxQuickChipAmount(scanMeta)

        val targetAmount = when {
            configuredFallbackMin > fare -> OfferParser.roundUpToHundred(configuredFallbackMin)
            maxQuickChip > fare.roundToInt() -> maxQuickChip
            fare > 0.0 -> OfferParser.roundUpToHundred(fare + 1000.0)
            else -> OfferParser.roundUpToHundred(settings.ratePer1Km.coerceAtLeast(1000.0))
        }
        if (targetAmount <= 0) return

        val fbLine = "Rec:${OfferParser.formatKmPublic(pickupKm)}km | A->B:0.0km | Rate:${OfferParser.formatRatePublic(settings.ratePer1Km)} | Cnt:$targetAmount | COUNTER_FB"
        Log.i(TAG, fbLine)
        showLiveEvalToastIfDue(now = now, screenHash = screenHash, debugLine = fbLine, force = true)

        armedInDriverDetailUntilMs = 0L
        armedInDriverOffer = null
        lastStep1ScreenHash = screenHash
        lastOfferSignature = sig
        lastProcessedTimestampMs = now

        pendingCounterOfferAmount = targetAmount
        pendingCounterPickupKm = pickupKm
        pendingCounterTripKm = 0.0
        pendingCounterRatePerKm = settings.ratePer1Km
        pendingCounterMinRequired = maxOf(configuredFallbackMin, targetAmount.toDouble())
        pendingCounterHasIntermediateStop = hasStop
        pendingCounterOriginalOffer = fare.roundToInt()
        pendingCounterMaxQuickChipAmount = maxOf(pendingCounterMaxQuickChipAmount, maxQuickChip)
        pendingCounterLastValidAmount = 0
        pendingCounterCardKey = openedCardKey
        pendingCounterCardAliasKey = openedCardAliasKey
        pendingCounterOfferSignature = sig
        pendingCounterOfferUntilMs = now + COUNTER_OFFER_WINDOW_MS
        pendingCounterPencilTappedAtMs = 0L
        pendingCounterPencilAwaitingVerify = false
        lastCounterTextSetAtMs = 0L

        launchCounterOfferSequence(
            settings = settings,
            initialPencilNode = scanMeta.pencilButtonNode,
            initialMeta = scanMeta,
            initialTexts = liveScreenTexts,
            counterAmount = targetAmount,
            tapDurationMs = tapDurationMs,
            debugLine = fbLine
        )
    }

    private fun clearPendingCounterOffer(cancelJob: Boolean = true) {
        if (cancelJob) {
            counterSequenceJob?.cancel()
        }
        counterSequenceJob = null
        pendingCounterOfferAmount = 0
        pendingCounterPickupKm = 0.0
        pendingCounterTripKm = 0.0
        pendingCounterRatePerKm = 0.0
        pendingCounterMinRequired = 0.0
        pendingCounterHasIntermediateStop = false
        pendingCounterOriginalOffer = 0
        pendingCounterMaxQuickChipAmount = 0
        pendingCounterLastValidAmount = 0
        pendingCounterCardKey = null
        pendingCounterCardAliasKey = null
        pendingCounterOfferSignature = null
        pendingCounterOfferUntilMs = 0L
        pendingCounterPencilTappedAtMs = 0L
        pendingCounterPencilAwaitingVerify = false
        lastCounterTextSetAtMs = 0L
    }

    private fun launchCounterOfferSequence(
        settings: BotSettings,
        initialPencilNode: AccessibilityNodeInfo?,
        initialMeta: InDriverTreeScanMeta,
        initialTexts: List<String>,
        counterAmount: Int,
        tapDurationMs: Long,
        debugLine: String,
    ) {
        counterSequenceJob?.cancel()
        counterSequenceJob = serviceScope.launch {
            var currentMeta = initialMeta
            if (currentMeta.counterInputNode != null) {
                if (!refreshPendingCounterTargetFromScreen(currentMeta, initialTexts, tapDurationMs)) {
                    return@launch
                }
                writeAndSubmitCounterInSequence(currentMeta, initialTexts, tapDurationMs)
                return@launch
            }

            val editableRect = resolveEditableCounterRect()
            if (editableRect != null) {
                val (node1, tap1Coords) = findTargetPointInsideRect(
                    rect = editableRect,
                    meta = currentMeta,
                    preferPencil = false,
                    attemptIndex = 0
                )
                if (tap1Coords == null) {
                    closeDetailCardFromSequence("COUNTER_NO_SAFE_ARROW • $debugLine", tapDurationMs)
                    return@launch
                }
                val tap1Ok = dispatchTapInsideRectWithPassThrough(
                    node = node1,
                    rect = editableRect,
                    x = tap1Coords.first,
                    y = tap1Coords.second,
                    tapDurationMs = tapDurationMs
                )
                if (!tap1Ok) {
                    closeDetailCardFromSequence("COUNTER_TAP1_FAIL • $debugLine", tapDurationMs)
                    return@launch
                }

                Log.i(
                    TAG,
                    "COUNTER_TAP1_ARROW | (${tap1Coords.first.roundToInt()},${tap1Coords.second.roundToInt()}) | rect=[${editableRect.left},${editableRect.top},${editableRect.right},${editableRect.bottom}]"
                )
                pendingCounterPencilTappedAtMs = System.currentTimeMillis()
                pendingCounterPencilAwaitingVerify = true
                pendingCounterOfferUntilMs = pendingCounterPencilTappedAtMs + COUNTER_ARROW_TO_PENCIL_DELAY_MS + COUNTER_OFFER_WINDOW_MS
                BotConfig.updateLastOfferSummary("Flechita tocada • esperando ${COUNTER_ARROW_TO_PENCIL_DELAY_MS}ms...")

                // 2. Espera exacta de 2000 ms para absorber latencia de red / renderizado
                delay(COUNTER_ARROW_TO_PENCIL_DELAY_MS)
                if (!serviceActive || !LicenseSessionGuard.isOperationAuthorized()) {
                    clearPendingCounterOffer(cancelJob = false)
                    return@launch
                }
                val liveSettingsAfterWait = BotConfig.getSettings(this@InDriverAccessibilityService)
                if (!liveSettingsAfterWait.botEnabled ||
                    liveSettingsAfterWait.activeProfile != BotProfile.INDRIVER ||
                    !liveSettingsAfterWait.counterOfferEnabled
                ) {
                    clearPendingCounterOffer(cancelJob = false)
                    return@launch
                }

                val postWait = rescanWindowMetaWithTexts()
                if (postWait == null) {
                    clearPendingCounterOffer(cancelJob = false)
                    return@launch
                }
                val (afterWaitMeta, afterWaitTexts) = postWait
                val chipMaxAfterWait = extractMaxQuickChipAmount(afterWaitMeta)
                if (chipMaxAfterWait > pendingCounterMaxQuickChipAmount) {
                    pendingCounterMaxQuickChipAmount = chipMaxAfterWait
                }

                if (!hasCounterOfferViewOpen(afterWaitMeta, cardCount = 1)) {
                    clearPendingCounterOffer(cancelJob = false)
                    return@launch
                }

                if (afterWaitMeta.counterInputNode != null) {
                    pendingCounterPencilAwaitingVerify = false
                    Log.i(TAG, "PENCIL_TAP_OK | Campo numérico abierto tras flechita + ${COUNTER_ARROW_TO_PENCIL_DELAY_MS}ms")
                    if (!refreshPendingCounterTargetFromScreen(afterWaitMeta, afterWaitTexts, tapDurationMs)) {
                        return@launch
                    }
                    writeAndSubmitCounterInSequence(afterWaitMeta, afterWaitTexts, tapDurationMs)
                    return@launch
                }

                // 3. Toque 2 dentro del MISMO rectángulo/cuadrado sobre el lápiz (ignorando botones vecinos)
                val activeRectAfterWait = resolveEditableCounterRect() ?: editableRect
                val (node2, tap2Coords) = findTargetPointInsideRect(
                    rect = activeRectAfterWait,
                    meta = afterWaitMeta,
                    preferPencil = true,
                    attemptIndex = 0
                )
                if (tap2Coords == null) {
                    pendingCounterPencilAwaitingVerify = false
                    closeDetailCardFromSequence("PENCIL_NO_SAFE_TARGET • $debugLine", tapDurationMs)
                    return@launch
                }
                val tap2Ok = dispatchTapInsideRectWithPassThrough(
                    node = node2,
                    rect = activeRectAfterWait,
                    x = tap2Coords.first,
                    y = tap2Coords.second,
                    tapDurationMs = tapDurationMs
                )
                if (!tap2Ok) {
                    pendingCounterPencilAwaitingVerify = false
                    closeDetailCardFromSequence("PENCIL_TAP_FAIL • $debugLine", tapDurationMs)
                    return@launch
                }

                Log.i(
                    TAG,
                    "COUNTER_TAP2_PENCIL | (${tap2Coords.first.roundToInt()},${tap2Coords.second.roundToInt()}) | rect=[${activeRectAfterWait.left},${activeRectAfterWait.top},${activeRectAfterWait.right},${activeRectAfterWait.bottom}]"
                )
                pendingCounterPencilTappedAtMs = System.currentTimeMillis()
                pendingCounterPencilAwaitingVerify = true
                pendingCounterOfferUntilMs = pendingCounterPencilTappedAtMs + COUNTER_OFFER_WINDOW_MS

                delay(INPUT_OPEN_WAIT_MS)
                if (!pendingCounterPencilAwaitingVerify || pendingCounterOfferAmount <= 0) return@launch

                var openPair = rescanWindowMetaWithTexts()
                if (openPair?.first?.counterInputNode == null) {
                    delay(INPUT_OPEN_RETRY_WAIT_MS)
                    if (!pendingCounterPencilAwaitingVerify || pendingCounterOfferAmount <= 0) return@launch
                    openPair = rescanWindowMetaWithTexts()
                }

                // Si no hubo nodo explícito y el campo aún no abrió, muestrear solo puntos seguros dentro del mismo rectángulo
                var sampleAttempt = 1
                while (openPair?.first?.counterInputNode == null && node2 == null && sampleAttempt <= 2) {
                    val latestMeta = openPair?.first ?: afterWaitMeta
                    if (!hasCounterOfferViewOpen(latestMeta, cardCount = 1)) {
                        clearPendingCounterOffer(cancelJob = false)
                        return@launch
                    }
                    val (_, sampleCoords) = findTargetPointInsideRect(
                        rect = activeRectAfterWait,
                        meta = latestMeta,
                        preferPencil = true,
                        attemptIndex = sampleAttempt
                    )
                    if (sampleCoords == null) break
                    val sampleOk = dispatchTapInsideRectWithPassThrough(
                        node = null,
                        rect = activeRectAfterWait,
                        x = sampleCoords.first,
                        y = sampleCoords.second,
                        tapDurationMs = tapDurationMs
                    )
                    if (!sampleOk) break
                    Log.i(
                        TAG,
                        "COUNTER_TAP2_SAMPLE_$sampleAttempt | (${sampleCoords.first.roundToInt()},${sampleCoords.second.roundToInt()})"
                    )
                    delay(INPUT_OPEN_RETRY_WAIT_MS)
                    if (!pendingCounterPencilAwaitingVerify || pendingCounterOfferAmount <= 0) return@launch
                    openPair = rescanWindowMetaWithTexts()
                    sampleAttempt++
                }

                val openedMeta = openPair?.first
                val openedTexts = openPair?.second.orEmpty()
                if (openedMeta?.counterInputNode != null) {
                    pendingCounterPencilAwaitingVerify = false
                    Log.i(TAG, "PENCIL_TAP_OK | Campo de monto abierto dentro del rectángulo")
                    if (!refreshPendingCounterTargetFromScreen(openedMeta, openedTexts, tapDurationMs)) {
                        return@launch
                    }
                    writeAndSubmitCounterInSequence(openedMeta, openedTexts, tapDurationMs)
                    return@launch
                }

                pendingCounterPencilAwaitingVerify = false
                closeDetailCardFromSequence("PENCIL_TAP_FAIL • $debugLine", tapDurationMs)
                return@launch
            }

            // 1. Localizar el área rectangular derecha automática si el puntero editable no está activo
            val area = findCounterRectangularArea(
                meta = currentMeta,
                settings = settings,
                preferredNode = initialPencilNode
            )
            val areaRect = area.second
            val areaNode = area.first
            if (areaRect == null && areaNode == null) {
                closeDetailCardFromSequence("COUNTER_AREA_NOT_FOUND • $debugLine", tapDurationMs)
                return@launch
            }

            val areaX = (areaRect?.centerX() ?: settings.inDriverPencilX).toFloat()
            val areaY = (areaRect?.centerY() ?: settings.inDriverPencilY).toFloat()
            val savedRect = areaRect?.let { Rect(it) }

            // Toque 1: área rectangular (flechita)
            val tap1Ok = when {
                areaNode != null -> clickNodeOrBounds(areaNode, tapDurationMs)
                areaX > 0f && areaY > 0f -> RapidFireEngine.dispatchUltraFastTap(
                    service = this@InDriverAccessibilityService,
                    x = areaX,
                    y = areaY,
                    durationMs = tapDurationMs
                )
                else -> false
            }
            if (!tap1Ok) {
                closeDetailCardFromSequence("COUNTER_TAP1_FAIL • $debugLine", tapDurationMs)
                return@launch
            }

            Log.i(TAG, "COUNTER_TAP1_ARROW | (${areaX.roundToInt()},${areaY.roundToInt()})")
            pendingCounterPencilTappedAtMs = System.currentTimeMillis()
            pendingCounterPencilAwaitingVerify = true
            pendingCounterOfferUntilMs = pendingCounterPencilTappedAtMs + COUNTER_ARROW_TO_PENCIL_DELAY_MS + COUNTER_OFFER_WINDOW_MS
            BotConfig.updateLastOfferSummary("Flechita tocada • esperando ${COUNTER_ARROW_TO_PENCIL_DELAY_MS}ms...")

            // 2. Espera exacta de 2000 ms para absorber latencia de red / renderizado
            delay(COUNTER_ARROW_TO_PENCIL_DELAY_MS)
            if (!serviceActive || !LicenseSessionGuard.isOperationAuthorized()) {
                clearPendingCounterOffer(cancelJob = false)
                return@launch
            }
            val liveSettingsAfterWait = BotConfig.getSettings(this@InDriverAccessibilityService)
            if (!liveSettingsAfterWait.botEnabled ||
                liveSettingsAfterWait.activeProfile != BotProfile.INDRIVER ||
                !liveSettingsAfterWait.counterOfferEnabled
            ) {
                clearPendingCounterOffer(cancelJob = false)
                return@launch
            }

            val postWait = rescanWindowMetaWithTexts()
            if (postWait == null) {
                clearPendingCounterOffer(cancelJob = false)
                return@launch
            }
            val (afterWaitMeta, afterWaitTexts) = postWait
            currentMeta = afterWaitMeta
            val chipMaxAfterWait = extractMaxQuickChipAmount(afterWaitMeta)
            if (chipMaxAfterWait > pendingCounterMaxQuickChipAmount) {
                pendingCounterMaxQuickChipAmount = chipMaxAfterWait
            }

            // Verificar que la vista de contraoferta siga abierta tras los 2000 ms (evita toques fantasma)
            if (!hasCounterOfferViewOpen(afterWaitMeta, cardCount = 1)) {
                clearPendingCounterOffer(cancelJob = false)
                return@launch
            }

            // Si tras el primer toque ya quedó abierto el campo numérico, recalcular A->B * casilla y escribir
            if (afterWaitMeta.counterInputNode != null) {
                pendingCounterPencilAwaitingVerify = false
                Log.i(TAG, "PENCIL_TAP_OK | Campo numérico abierto tras flechita + ${COUNTER_ARROW_TO_PENCIL_DELAY_MS}ms")
                if (!refreshPendingCounterTargetFromScreen(afterWaitMeta, afterWaitTexts, tapDurationMs)) {
                    return@launch
                }
                writeAndSubmitCounterInSequence(afterWaitMeta, afterWaitTexts, tapDurationMs)
                return@launch
            }

            // 3. Toque 2: MISMA área rectangular (lápiz)
            val sameAreaNode = findNodeInSameRectangularArea(
                meta = afterWaitMeta,
                targetRect = savedRect,
                areaX = areaX,
                areaY = areaY
            )
            val tap2Ok = if (sameAreaNode != null) {
                clickNodeOrBounds(sameAreaNode, tapDurationMs)
            } else {
                RapidFireEngine.dispatchUltraFastTap(
                    service = this@InDriverAccessibilityService,
                    x = areaX,
                    y = areaY,
                    durationMs = tapDurationMs
                )
            }
            if (!tap2Ok) {
                pendingCounterPencilAwaitingVerify = false
                closeDetailCardFromSequence("PENCIL_TAP_FAIL • $debugLine", tapDurationMs)
                return@launch
            }

            Log.i(TAG, "COUNTER_TAP2_PENCIL | (${areaX.roundToInt()},${areaY.roundToInt()})")
            pendingCounterPencilTappedAtMs = System.currentTimeMillis()
            pendingCounterPencilAwaitingVerify = true
            pendingCounterOfferUntilMs = pendingCounterPencilTappedAtMs + COUNTER_OFFER_WINDOW_MS

            // 4. Tiempo prudencial para apertura del teclado / campo de monto antes de leer A->B * casilla
            delay(INPUT_OPEN_WAIT_MS)
            if (!pendingCounterPencilAwaitingVerify || pendingCounterOfferAmount <= 0) return@launch

            var openPair = rescanWindowMetaWithTexts()
            if (openPair?.first?.counterInputNode == null) {
                delay(INPUT_OPEN_RETRY_WAIT_MS)
                if (!pendingCounterPencilAwaitingVerify || pendingCounterOfferAmount <= 0) return@launch
                openPair = rescanWindowMetaWithTexts()
            }

            // Respaldo adicional solo si existe coordenada de lápiz configurada lejos del área detectada
            if (openPair?.first?.counterInputNode == null &&
                liveSettingsAfterWait.inDriverPencilX > 0 &&
                liveSettingsAfterWait.inDriverPencilY > 0
            ) {
                val fbDist = abs(liveSettingsAfterWait.inDriverPencilX - areaX) +
                    abs(liveSettingsAfterWait.inDriverPencilY - areaY)
                if (fbDist > 36f) {
                    val fbOk = RapidFireEngine.dispatchUltraFastTap(
                        service = this@InDriverAccessibilityService,
                        x = liveSettingsAfterWait.inDriverPencilX.toFloat(),
                        y = liveSettingsAfterWait.inDriverPencilY.toFloat(),
                        durationMs = tapDurationMs
                    )
                    if (fbOk) {
                        delay(INPUT_OPEN_RETRY_WAIT_MS)
                        openPair = rescanWindowMetaWithTexts()
                    }
                }
            }

            val openedMeta = openPair?.first
            val openedTexts = openPair?.second.orEmpty()
            if (openedMeta?.counterInputNode != null) {
                pendingCounterPencilAwaitingVerify = false
                Log.i(TAG, "PENCIL_TAP_OK | Campo de monto abierto")
                if (!refreshPendingCounterTargetFromScreen(openedMeta, openedTexts, tapDurationMs)) {
                    return@launch
                }
                writeAndSubmitCounterInSequence(openedMeta, openedTexts, tapDurationMs)
                return@launch
            }

            pendingCounterPencilAwaitingVerify = false
            closeDetailCardFromSequence("PENCIL_TAP_FAIL • $debugLine", tapDurationMs)
        }
    }

    private fun refreshPendingCounterTargetFromScreen(
        meta: InDriverTreeScanMeta,
        texts: List<String>,
        tapDurationMs: Long,
    ): Boolean {
        val liveSettings = BotConfig.getSettings(this)
        if (!liveSettings.ratePer1Km.isFinite() || liveSettings.ratePer1Km <= 0.0) {
            val sinTarifa = "Rec:${OfferParser.formatKmPublic(pendingCounterPickupKm)}km | A->B:${OfferParser.formatKmPublic(pendingCounterTripKm)}km | Rate:0 | Cnt:0 | SIN_TARIFA_KM"
            closeDetailCardFromSequence(sinTarifa, tapDurationMs)
            return false
        }

        pendingCounterRatePerKm = liveSettings.ratePer1Km
        val liveOffer = OfferParser.extractAndNormalize(texts)
        if (liveOffer != null && !liveOffer.isPickupOnlyPreview && liveOffer.tripKm > 0.0) {
            val effectiveHasStop = pendingCounterHasIntermediateStop || liveOffer.hasIntermediateStop
            pendingCounterHasIntermediateStop = effectiveHasStop
            val normalizedLiveOffer = if (effectiveHasStop && !liveOffer.hasIntermediateStop) {
                liveOffer.copy(hasIntermediateStop = true)
            } else {
                liveOffer
            }
            val eval = OfferParser.evaluate(normalizedLiveOffer, liveSettings)
            pendingCounterPickupKm = normalizedLiveOffer.pickupKm
            pendingCounterTripKm = normalizedLiveOffer.tripKm
            pendingCounterOriginalOffer = normalizedLiveOffer.fare.roundToInt()

            if (eval.action == OfferAction.REJECT) {
                closeDetailCardFromSequence(OfferParser.formatDebugSummary(eval.offer, eval), tapDurationMs)
                return false
            }
            if (eval.action == OfferAction.ACCEPT && meta.acceptButtonNode != null) {
                val now = System.currentTimeMillis()
                val debugAccept = OfferParser.formatDebugSummary(eval.offer, eval)
                clearPendingCounterOffer(cancelJob = false)
                if (clickNodeOrBounds(meta.acceptButtonNode!!, tapDurationMs)) {
                    markCurrentOpenedCardSeen(now, eval.offer, texts)
                    reportAsync {
                        val count = BotConfig.incrementAcceptedCount()
                        BotConfig.updateLastOfferSummary("$debugAccept • Total: $count")
                    }
                    return false
                }
            }
            pendingCounterMinRequired = eval.requiredFare
            val recalculated = eval.counterOfferAmount ?: OfferParser.roundUpToHundred(eval.requiredFare)
            if (recalculated > 0) {
                pendingCounterOfferAmount = recalculated
            }
        } else if (pendingCounterTripKm > 0.0) {
            val minReq = OfferParser.calculateRequiredFare(
                tripKm = pendingCounterTripKm,
                hasIntermediateStop = pendingCounterHasIntermediateStop,
                settings = liveSettings
            )
            pendingCounterMinRequired = minReq
            val recalculated = OfferParser.roundUpToHundred(minReq)
            if (recalculated > 0) {
                pendingCounterOfferAmount = recalculated
            }
        }
        return pendingCounterOfferAmount > 0
    }

    private suspend fun writeAndSubmitCounterInSequence(
        initialMeta: InDriverTreeScanMeta,
        initialTexts: List<String>,
        tapDurationMs: Long,
    ) {
        val targetAmount = pendingCounterOfferAmount
        if (targetAmount <= 0) return
        val inputNode = initialMeta.counterInputNode ?: return

        val liveSettings = BotConfig.getSettings(this)
        val liveFloorFare = liveSettings.serviceFloorFare
            .takeIf { it.isFinite() && it > 0.0 }
            ?.let { OfferParser.roundUpToHundred(it) } ?: 0
        val minAllowedAmount = maxOf(pendingCounterOriginalOffer + 1, liveFloorFare)

        val preExisting = extractDigitsInt(inputNode.text?.toString())
        val initialSubmit = resolveBestCounterSubmitNode(initialMeta)
        if (preExisting >= minAllowedAmount &&
            preExisting < targetAmount &&
            !hasCounterInputErrorOrRedState(
                inputNode = inputNode,
                submitNode = initialSubmit,
                texts = initialTexts,
                targetAmount = preExisting,
                originalOffer = pendingCounterOriginalOffer
            )
        ) {
            pendingCounterLastValidAmount = preExisting
        }

        writeCounterAmountToInput(inputNode, targetAmount.toString())
        lastCounterTextSetAtMs = System.currentTimeMillis()
        pendingCounterOfferUntilMs = lastCounterTextSetAtMs + COUNTER_OFFER_WINDOW_MS

        // 1) Esperar ~350-500 ms para que el campo valide el número y ocultar teclado si cubre el botón Ofertar
        delay(COUNTER_SUBMIT_VERIFY_DELAY_MS)
        if (pendingCounterOfferAmount <= 0) return

        var (verifyMeta, verifyTexts) = ensureCounterSubmitReadyAfterWrite(
            fallbackMeta = initialMeta,
            fallbackTexts = initialTexts
        )
        var verifyInput = verifyMeta.counterInputNode
        var verifySubmit = resolveBestCounterSubmitNode(verifyMeta)
        var actualDigits = extractDigitsInt(verifyInput?.text?.toString())
        if (actualDigits == 0 && verifyInput != null) {
            writeCounterAmountToInput(verifyInput, targetAmount.toString())
            lastCounterTextSetAtMs = System.currentTimeMillis()
            delay(COUNTER_SUBMIT_VERIFY_DELAY_MS)
            if (pendingCounterOfferAmount <= 0) return
            val retryReady = ensureCounterSubmitReadyAfterWrite(
                fallbackMeta = verifyMeta,
                fallbackTexts = verifyTexts
            )
            verifyMeta = retryReady.first
            verifyTexts = retryReady.second
            verifyInput = verifyMeta.counterInputNode
            verifySubmit = resolveBestCounterSubmitNode(verifyMeta)
            actualDigits = extractDigitsInt(verifyInput?.text?.toString())
        }
        val hasRedOrError = hasCounterInputErrorOrRedState(
            inputNode = verifyInput,
            submitNode = verifySubmit,
            texts = verifyTexts,
            targetAmount = targetAmount,
            originalOffer = pendingCounterOriginalOffer
        )

        if (!hasRedOrError && actualDigits in minAllowedAmount until targetAmount) {
            pendingCounterLastValidAmount = actualDigits
        }

        // 1) Valor exacto admitido (sin error/rojo y botón ofertar habilitado o con respaldo de modal)
        if (actualDigits == targetAmount && !hasRedOrError && (verifySubmit == null || verifySubmit.isEnabled)) {
            if (submitCounterWithVerifyAndRetry(verifyMeta, verifyTexts, liveSettings, usedAmount = targetAmount, tapDurationMs = tapDurationMs)) {
                return
            }
        }

        // 2) Si inDriver recortó/ajustó automáticamente al último valor admitido sin marcar rojo
        if (actualDigits in minAllowedAmount until targetAmount &&
            !hasRedOrError &&
            (verifySubmit == null || verifySubmit.isEnabled)
        ) {
            pendingCounterLastValidAmount = actualDigits
            if (submitCounterWithVerifyAndRetry(verifyMeta, verifyTexts, liveSettings, usedAmount = actualDigits, tapDurationMs = tapDurationMs)) {
                return
            }
        }

        // 3) Si inDriver marcó rojo / tope / deshabilitó enviar: probar tope explícito, último admitido y escalones descendentes
        val candidates = buildCappedCounterCandidates(
            targetAmount = targetAmount,
            originalOffer = pendingCounterOriginalOffer,
            minAllowedAmount = minAllowedAmount,
            screenTexts = verifyTexts,
            meta = verifyMeta
        )

        for (candidate in candidates) {
            val activeInput = rescanWindowMeta()?.counterInputNode ?: verifyInput ?: break
            writeCounterAmountToInput(activeInput, candidate.toString())
            delay(COUNTER_CAP_RETRY_DELAY_MS)
            if (pendingCounterOfferAmount <= 0) return

            val (capMeta, capTexts) = ensureCounterSubmitReadyAfterWrite(
                fallbackMeta = verifyMeta,
                fallbackTexts = verifyTexts
            )
            val capInput = capMeta.counterInputNode
            val capSubmit = resolveBestCounterSubmitNode(capMeta)
            val capDigits = extractDigitsInt(capInput?.text?.toString())

            val effectiveAmount = if (capDigits > 0) capDigits else candidate
            val capRedOrError = hasCounterInputErrorOrRedState(
                inputNode = capInput,
                submitNode = capSubmit,
                texts = capTexts,
                targetAmount = effectiveAmount,
                originalOffer = pendingCounterOriginalOffer
            )
            if (!capRedOrError && (capSubmit == null || capSubmit.isEnabled) && effectiveAmount >= minAllowedAmount) {
                pendingCounterLastValidAmount = effectiveAmount
                if (submitCounterWithVerifyAndRetry(capMeta, capTexts, liveSettings, usedAmount = effectiveAmount, tapDurationMs = tapDurationMs)) {
                    return
                }
            }
        }

        // 4) Respaldo final: aplicar el último valor admitido válido conocido o chip rápido más alto (>= piso)
        val finalMeta = rescanWindowMeta() ?: verifyMeta
        val finalSubmit = resolveBestCounterSubmitNode(finalMeta)
        if (pendingCounterLastValidAmount >= minAllowedAmount &&
            finalMeta.counterInputNode != null &&
            (finalSubmit == null || finalSubmit.isEnabled)
        ) {
            writeCounterAmountToInput(finalMeta.counterInputNode!!, pendingCounterLastValidAmount.toString())
            delay(COUNTER_CAP_RETRY_DELAY_MS)
            val recheckPair = ensureCounterSubmitReadyAfterWrite(
                fallbackMeta = finalMeta,
                fallbackTexts = verifyTexts
            )
            val recheck = recheckPair.first
            val recheckSubmit = resolveBestCounterSubmitNode(recheck)
            val recheckDigits = extractDigitsInt(recheck.counterInputNode?.text?.toString()).takeIf { it > 0 }
                ?: pendingCounterLastValidAmount
            val recheckRed = hasCounterInputErrorOrRedState(
                inputNode = recheck.counterInputNode,
                submitNode = recheckSubmit,
                texts = recheckPair.second,
                targetAmount = recheckDigits,
                originalOffer = pendingCounterOriginalOffer
            )
            if (!recheckRed && (recheckSubmit == null || recheckSubmit.isEnabled) &&
                recheckDigits >= minAllowedAmount &&
                submitCounterWithVerifyAndRetry(recheck, recheckPair.second, liveSettings, usedAmount = recheckDigits, tapDurationMs = tapDurationMs)
            ) {
                return
            }
        }

        val bestChip = selectHighestQuickOfferChip(finalMeta, minAllowedAmount - 1)
        if (bestChip != null) {
            val chipAmount = parseQuickChipAmount(bestChip)
            if (chipAmount >= minAllowedAmount && clickNodeOrBounds(bestChip.node, tapDurationMs)) {
                delay(COUNTER_CAP_RETRY_DELAY_MS)
                val postChipPair = rescanWindowMetaWithTexts()
                val postChipMeta = postChipPair?.first
                val postChipSubmit = postChipMeta?.let { resolveBestCounterSubmitNode(it) }
                if (postChipSubmit != null && postChipSubmit.isEnabled) {
                    if (submitCounterWithVerifyAndRetry(
                            meta = postChipMeta,
                            texts = postChipPair.second,
                            settings = liveSettings,
                            usedAmount = chipAmount,
                            tapDurationMs = tapDurationMs
                        )
                    ) {
                        return
                    }
                }
                finalizeSubmittedCounter(chipAmount)
                return
            }
        }

        val failLine = buildCounterAuditLine(usedAmount = 0, actionLabel = "COUNTER_FAIL")
        closeDetailCardFromSequence(failLine, tapDurationMs)
    }

    private suspend fun ensureCounterSubmitReadyAfterWrite(
        fallbackMeta: InDriverTreeScanMeta,
        fallbackTexts: List<String>,
    ): Pair<InDriverTreeScanMeta, List<String>> {
        var pair = rescanWindowMetaWithTexts() ?: (fallbackMeta to fallbackTexts)
        val submitNode = resolveBestCounterSubmitNode(pair.first)
        if (dismissSoftKeyboardIfCovering(submitNode)) {
            delay(KEYBOARD_HIDE_WAIT_MS)
            pair = rescanWindowMetaWithTexts() ?: pair
        }
        return pair
    }

    private suspend fun submitCounterWithVerifyAndRetry(
        meta: InDriverTreeScanMeta,
        texts: List<String>,
        settings: BotSettings,
        usedAmount: Int,
        tapDurationMs: Long,
    ): Boolean {
        suspend fun performOfferClick(
            scanMeta: InDriverTreeScanMeta,
            preferCoordDirectly: Boolean,
        ): Boolean {
            val submitNode = resolveBestCounterSubmitNode(scanMeta)
            if (submitNode != null) {
                if (!preferCoordDirectly) {
                    val clicked = runCatching { RapidFireEngine.tryClickNodeOrAncestor(submitNode) }.getOrDefault(false)
                    if (clicked) return true
                }
                val r = Rect()
                submitNode.getBoundsInScreen(r)
                if (!r.isEmpty && r.centerX() > 0 && r.centerY() > 0) {
                    return dispatchTapWithPassThrough(r.centerX().toFloat(), r.centerY().toFloat(), tapDurationMs)
                }
            }
            val fallbackCoords = resolveCounterSubmitFallbackCoords(scanMeta, settings)
            if (fallbackCoords != null) {
                return dispatchTapWithPassThrough(fallbackCoords.first, fallbackCoords.second, tapDurationMs)
            }
            return false
        }

        // Intento 1 de pulsar OFERTAR
        val firstDispatched = performOfferClick(meta, preferCoordDirectly = false)
        if (!firstDispatched) {
            Log.w(TAG, "OFERTAR_NO_ENCONTRADO | Cnt:$usedAmount | sin nodo ni coordenada de envío")
            return false
        }

        delay(COUNTER_SUBMIT_RETRY_CHECK_MS)
        if (!serviceActive) return false

        val postPair = rescanWindowMetaWithTexts()
        val modalStillOpen = postPair != null &&
            postPair.first.counterInputNode != null &&
            hasCounterOfferViewOpen(postPair.first, cardCount = 1)
        if (!modalStillOpen) {
            Log.i(TAG, "OFERTAR_OK | Cnt:$usedAmount | modal cerrado tras envío")
            finalizeSubmittedCounter(usedAmount)
            return true
        }

        val postMeta = postPair!!.first
        val postTexts = postPair.second
        val postSubmit = resolveBestCounterSubmitNode(postMeta)
        if (hasCounterInputErrorOrRedState(postMeta.counterInputNode, postSubmit, postTexts, usedAmount, pendingCounterOriginalOffer)) {
            Log.w(TAG, "OFERTAR_RECHAZO_ROJO | Cnt:$usedAmount | error o tope al intentar ofertar")
            return false
        }

        // Reintento único tras ~400 ms si el modal sigue abierto sin error rojo
        Log.w(TAG, "OFERTAR_REINTENTO | Cnt:$usedAmount | modal sigue abierto tras ${COUNTER_SUBMIT_RETRY_CHECK_MS}ms")
        val retryReady = if (dismissSoftKeyboardIfCovering(postSubmit)) {
            delay(KEYBOARD_HIDE_WAIT_MS)
            rescanWindowMetaWithTexts() ?: postPair
        } else {
            postPair
        }
        val retryMeta = retryReady.first
        val retryDispatched = performOfferClick(retryMeta, preferCoordDirectly = true)
        if (!retryDispatched) {
            Log.w(TAG, "OFERTAR_NO_ENCONTRADO | Cnt:$usedAmount | sin botón ni coordenada en reintento")
            return false
        }

        delay(COUNTER_SUBMIT_RETRY_CHECK_MS)
        if (!serviceActive) return false
        val finalPair = rescanWindowMetaWithTexts()
        val stillOpenAfterRetry = finalPair != null &&
            finalPair.first.counterInputNode != null &&
            hasCounterOfferViewOpen(finalPair.first, cardCount = 1)
        if (!stillOpenAfterRetry) {
            Log.i(TAG, "OFERTAR_OK | Cnt:$usedAmount | enviado tras reintento")
            finalizeSubmittedCounter(usedAmount)
            return true
        }

        Log.w(TAG, "OFERTAR_NO_ENCONTRADO | Cnt:$usedAmount | modal siguió abierto tras reintento")
        return false
    }

    private suspend fun dispatchTapWithPassThrough(
        x: Float,
        y: Float,
        tapDurationMs: Long,
    ): Boolean {
        val dm = resources.displayMetrics
        val safeX = x.coerceIn(2f, (dm.widthPixels - 2).coerceAtLeast(2).toFloat())
        val safeY = y.coerceIn(2f, (dm.heightPixels - 2).coerceAtLeast(2).toFloat())
        FloatingBubbleService.setAutomationPassThrough(true)
        return try {
            RapidFireEngine.dispatchUltraFastTap(
                service = this@InDriverAccessibilityService,
                x = safeX,
                y = safeY,
                durationMs = tapDurationMs
            )
        } finally {
            delay(40L)
            FloatingBubbleService.setAutomationPassThrough(false)
        }
    }

    private fun getSoftKeyboardWindowBounds(): Rect? {
        val winList = runCatching { windows }.getOrNull() ?: return null
        for (win in winList) {
            if (win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                val r = Rect()
                win.getBoundsInScreen(r)
                return r
            }
        }
        return null
    }

    private fun dismissSoftKeyboardIfCovering(submitNode: AccessibilityNodeInfo?): Boolean {
        val imeRect = getSoftKeyboardWindowBounds() ?: return false
        val shouldHide = if (submitNode == null || !submitNode.isVisibleToUser) {
            true
        } else {
            val r = Rect()
            submitNode.getBoundsInScreen(r)
            r.isEmpty || (!imeRect.isEmpty && (Rect.intersects(r, imeRect) || r.bottom >= imeRect.top - 8))
        }
        if (!shouldHide) return false
        Log.i(TAG, "OFERTAR_TECLADO_OCULTANDO | ime=$imeRect")
        runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
        return true
    }

    private fun resolveBestCounterSubmitNode(meta: InDriverTreeScanMeta): AccessibilityNodeInfo? {
        val inputRect = meta.counterInputNode?.let { inp ->
            Rect().also { inp.getBoundsInScreen(it) }.takeIf { !it.isEmpty }
        }

        val scoredExplicit = meta.counterSubmitCandidates
            .asSequence()
            .filter { cand ->
                cand.node.isEnabled &&
                    cand.node.isVisibleToUser &&
                    !isCloseKeywordNode(cand.text, cand.desc) &&
                    COUNTER_EXCLUDED_KEYWORDS.none { kw ->
                        cand.text.contains(kw, ignoreCase = true) || cand.desc.contains(kw, ignoreCase = true)
                    } &&
                    (inputRect == null || cand.bounds.centerY() >= inputRect.top - 12)
            }
            .maxByOrNull { cand ->
                var score = 0
                val combined = "${cand.text} ${cand.desc}".lowercase()
                if (combined.contains("ofertar") || combined.contains("enviar oferta") || combined.contains("proponer")) {
                    score += 30_000
                } else if (combined.contains("enviar") || combined.contains("ofrecer") || combined.contains("send")) {
                    score += 20_000
                }
                if (inputRect != null && cand.bounds.top >= inputRect.bottom - 8) score += 10_000
                if (cand.bounds.width() >= 220) score += 2_000
                score += cand.bounds.centerY()
                score
            }
        if (scoredExplicit != null) return scoredExplicit.node

        meta.counterSubmitNode?.let { explicit ->
            if (explicit.isEnabled && explicit.isVisibleToUser) {
                val r = Rect()
                explicit.getBoundsInScreen(r)
                if (inputRect == null || r.isEmpty || r.centerY() >= inputRect.top - 12) {
                    return explicit
                }
            }
        }

        findBottomModalSubmitNode(meta)?.let { return it }

        val acceptFallback = meta.acceptButtonNode
        if (acceptFallback != null && acceptFallback.isEnabled && acceptFallback.isVisibleToUser) {
            val r = Rect()
            acceptFallback.getBoundsInScreen(r)
            if (inputRect == null || (!r.isEmpty && r.centerY() >= inputRect.top - 8)) {
                return acceptFallback
            }
        }
        return null
    }

    private fun findBottomModalSubmitNode(meta: InDriverTreeScanMeta): AccessibilityNodeInfo? {
        val inputNode = meta.counterInputNode ?: return null
        val inputRect = Rect().also { inputNode.getBoundsInScreen(it) }
        if (inputRect.isEmpty) return null

        val dm = resources.displayMetrics
        val minWidth = (dm.widthPixels * 0.35f).toInt().coerceAtLeast(180)
        val closeBounds = meta.closeButtonBounds
        return meta.modalClickableButtonCandidates
            .asSequence()
            .filter { cand ->
                cand.node.isEnabled &&
                    cand.node.isVisibleToUser &&
                    cand.bounds.top >= inputRect.bottom - 12 &&
                    cand.bounds.width() >= minWidth &&
                    cand.bounds.height() in 44..240 &&
                    !isCloseKeywordNode(cand.text, cand.desc) &&
                    COUNTER_EXCLUDED_KEYWORDS.none { kw ->
                        cand.text.contains(kw, ignoreCase = true) || cand.desc.contains(kw, ignoreCase = true)
                    } &&
                    (closeBounds == null || !Rect.intersects(cand.bounds, closeBounds))
            }
            .maxByOrNull { cand -> cand.bounds.width() * 4 + cand.bounds.centerY() }
            ?.node
    }

    private fun resolveCounterSubmitFallbackCoords(
        meta: InDriverTreeScanMeta,
        settings: BotSettings,
    ): Pair<Float, Float>? {
        if (settings.inDriverSubmitX > 0 && settings.inDriverSubmitY > 0) {
            return settings.inDriverSubmitX.toFloat() to settings.inDriverSubmitY.toFloat()
        }
        findBottomModalSubmitNode(meta)?.let { btn ->
            val r = Rect()
            btn.getBoundsInScreen(r)
            if (!r.isEmpty && r.centerX() > 0 && r.centerY() > 0) {
                return r.centerX().toFloat() to r.centerY().toFloat()
            }
        }
        val inputNode = meta.counterInputNode ?: return null
        val inputRect = Rect().also { inputNode.getBoundsInScreen(it) }
        if (inputRect.isEmpty) return null

        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(720)
        val screenHeight = dm.heightPixels.coerceAtLeast(1280)
        val imeTop = getSoftKeyboardWindowBounds()?.takeIf { !it.isEmpty && it.top > inputRect.bottom }?.top ?: screenHeight
        val maxY = minOf(
            imeTop - 48,
            meta.closeButtonBounds?.let { it.top - 48 } ?: (screenHeight * 0.90f).toInt()
        ).coerceAtLeast(inputRect.bottom + 48)
        val targetY = (inputRect.bottom + 140).coerceIn(inputRect.bottom + 48, maxY)
        return (screenWidth * 0.50f) to targetY.toFloat()
    }

    private fun closeDetailCardFromSequence(
        reasonLine: String,
        tapDurationMs: Long,
    ) {
        val now = System.currentTimeMillis()
        val live = rescanWindowMetaWithTexts()
        val meta = live?.first
        val texts = live?.second.orEmpty()
        val detailOffer = if (texts.isNotEmpty()) OfferParser.extractAndNormalize(texts) else null

        markCurrentOpenedCardSeen(now, detailOffer, texts)
        armedInDriverDetailUntilMs = 0L
        armedInDriverOffer = null
        openedCardKey = null
        openedCardAliasKey = null
        openedCardAtMs = 0L
        clearPendingCounterOffer(cancelJob = false)

        Log.w(TAG, reasonLine)
        showLiveEvalToastIfDue(
            now = now,
            screenHash = texts.hashCode(),
            debugLine = reasonLine,
            force = true
        )
        reportAsync {
            BotConfig.updateLastOfferSummary(reasonLine)
        }

        val closeNode = meta?.closeButtonNode
        val closed = if (closeNode != null) {
            clickNodeOrBounds(closeNode, tapDurationMs)
        } else {
            false
        }
        if (!closed && meta != null &&
            (meta.closeButtonBounds != null || meta.acceptButtonNode != null || meta.quickOfferChips.isNotEmpty() || meta.pencilButtonNode != null || meta.counterInputNode != null)
        ) {
            runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
        }

        inDriverStabilizeUntilMs = System.currentTimeMillis() + CARD_CLOSE_STABILIZE_DELAY_MS
        scheduleStabilizedRescan(CARD_CLOSE_STABILIZE_DELAY_MS)
    }

    private fun dispatchCounterSubmit(
        submitNode: AccessibilityNodeInfo,
        usedAmount: Int,
        tapDurationMs: Long,
    ): Boolean {
        val sent = clickNodeOrBounds(submitNode, tapDurationMs)
        if (sent) {
            Log.i(TAG, "OFERTAR_OK | Cnt:$usedAmount")
            finalizeSubmittedCounter(usedAmount)
        }
        return sent
    }

    private fun finalizeSubmittedCounter(usedAmount: Int) {
        val now = System.currentTimeMillis()
        val sig = pendingCounterOfferSignature
        val logLine = buildCounterAuditLine(usedAmount = usedAmount, actionLabel = "COUNTER")

        val live = rescanWindowMetaWithTexts()
        val liveTexts = live?.second.orEmpty()
        val liveOffer = if (liveTexts.isNotEmpty()) OfferParser.extractAndNormalize(liveTexts) else null
        markCurrentOpenedCardSeen(
            now = now,
            detailOffer = liveOffer,
            liveTexts = liveTexts,
            ttlMs = COUNTER_SENT_WAIT_MS + SEEN_CARD_TTL_MS
        )

        lastCounterSubmittedSignature = sig
        lastCounterSubmittedAtMs = now
        lastCounterOfferShotMs = now
        awaitingPostCounterCloseCheck = true
        if (sig != null) lastOfferSignature = sig
        lastProcessedTimestampMs = now
        armedInDriverDetailUntilMs = 0L
        armedInDriverOffer = null
        openedCardKey = null
        openedCardAliasKey = null
        openedCardAtMs = 0L
        clearPendingCounterOffer(cancelJob = false)

        // Espera ~2800 ms tras enviar la contraoferta para que quede registrada y ver respuesta
        inDriverStabilizeUntilMs = now + COUNTER_SENT_WAIT_MS
        scheduleStabilizedRescan(COUNTER_SENT_WAIT_MS)

        Log.i(TAG, "$logLine | WAIT_${COUNTER_SENT_WAIT_MS}ms")
        showLiveEvalToastIfDue(
            now = now,
            screenHash = logLine.hashCode(),
            debugLine = logLine,
            force = true
        )
        reportAsync {
            val count = BotConfig.incrementAcceptedCount()
            BotConfig.updateLastOfferSummary("$logLine • Total: $count")
        }
    }

    private fun buildCounterAuditLine(usedAmount: Int, actionLabel: String): String {
        val pickupStr = OfferParser.formatKmPublic(pendingCounterPickupKm)
        val tripStr = OfferParser.formatKmPublic(pendingCounterTripKm)
        val rateStr = OfferParser.formatRatePublic(pendingCounterRatePerKm)
        return "Rec:${pickupStr}km | A->B:${tripStr}km | Rate:$rateStr | Cnt:$usedAmount | $actionLabel"
    }

    private fun buildCappedCounterCandidates(
        targetAmount: Int,
        originalOffer: Int,
        minAllowedAmount: Int = originalOffer + 1,
        screenTexts: List<String>,
        meta: InDriverTreeScanMeta,
    ): List<Int> {
        val floorAllowed = maxOf(originalOffer + 1, minAllowedAmount)
        val ordered = LinkedHashSet<Int>()
        extractMaxAllowedCounterFromTexts(screenTexts, targetAmount, originalOffer)
            ?.takeIf { it >= floorAllowed }
            ?.let { ordered.add(it) }
        if (pendingCounterLastValidAmount in floorAllowed until targetAmount) {
            ordered.add(pendingCounterLastValidAmount)
        }
        val chipFromMeta = extractMaxQuickChipAmount(meta)
        val bestChip = maxOf(pendingCounterMaxQuickChipAmount, chipFromMeta)
        if (bestChip in floorAllowed until targetAmount) {
            ordered.add(bestChip)
        } else if (bestChip >= floorAllowed && bestChip < targetAmount) {
            ordered.add(bestChip)
        }
        // Pasos descendentes para localizar el máximo admitido cuando inDriver marca rojo / bloquea el tope
        for (pct in listOf(0.90, 0.85, 0.80, 0.75, 0.70, 0.60, 0.50)) {
            val stepped = OfferParser.roundUpToHundred(targetAmount * pct)
            if (stepped in floorAllowed until targetAmount) {
                ordered.add(stepped)
            }
        }
        if (floorAllowed in (originalOffer + 1) until targetAmount) {
            ordered.add(floorAllowed)
        }
        return ordered.toList()
    }

    private fun extractMaxAllowedCounterFromTexts(
        texts: List<String>,
        targetAmount: Int,
        originalOffer: Int,
    ): Int? {
        for (raw in texts) {
            val match = COUNTER_CAP_HINT_REGEX.find(raw) ?: continue
            val parsed = OfferParser.parseLocalizedNumber(match.groupValues[1])?.roundToInt() ?: continue
            if (parsed in maxOf(100, originalOffer + 1) until targetAmount) {
                return parsed
            }
        }
        return null
    }

    private fun extractMaxQuickChipAmount(meta: InDriverTreeScanMeta): Int {
        return meta.quickOfferChips.maxOfOrNull { parseQuickChipAmount(it) } ?: 0
    }

    private fun selectHighestQuickOfferChip(
        meta: InDriverTreeScanMeta,
        minExclusiveOffer: Int,
    ): ScannedNodeBounds? {
        return meta.quickOfferChips
            .filter { parseQuickChipAmount(it) > minExclusiveOffer }
            .maxByOrNull { parseQuickChipAmount(it) }
    }

    private fun parseQuickChipAmount(chip: ScannedNodeBounds): Int {
        val raw = chip.text.ifEmpty { chip.desc }
        if (raw.isEmpty()) return 0
        val parsed = OfferParser.parseLocalizedNumber(raw.replace(Regex("""[^\d.,]"""), ""))?.roundToInt()
        if (parsed != null && parsed >= 100) return parsed
        return raw.filter { it.isDigit() }.toIntOrNull() ?: 0
    }

    private fun extractDigitsInt(raw: String?): Int {
        return raw.orEmpty().filter { it.isDigit() }.toIntOrNull() ?: 0
    }

    private fun rescanWindowMeta(): InDriverTreeScanMeta? {
        return rescanWindowMetaWithTexts()?.first
    }

    private fun rescanWindowMetaWithTexts(): Pair<InDriverTreeScanMeta, List<String>>? {
        val root = rootInActiveWindow ?: return null
        val meta = InDriverTreeScanMeta()
        val dummyNodeMap = HashMap<Int, AccessibilityNodeInfo>(64)
        val texts = ArrayList<String>(64)
        runCatching {
            captureInDriverSnapshot(
                node = root,
                nextId = intArrayOf(0),
                nodeMap = dummyNodeMap,
                allTexts = texts,
                meta = meta
            )
        }.getOrNull() ?: return null
        return meta to texts
    }

    private fun writeCounterAmountToInput(inputNode: AccessibilityNodeInfo, targetStr: String): Boolean {
        runCatching { inputNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        runCatching { inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }

        val existing = inputNode.text?.toString().orEmpty()
        if (existing.isNotEmpty() && existing.filter { it.isDigit() } != targetStr) {
            val selectArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existing.length)
            }
            runCatching { inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectArgs) }
            val clearArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            runCatching { inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs) }
        }

        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, targetStr)
        }
        return runCatching {
            inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
        }.getOrDefault(false)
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
            if (pendingCounterPencilAwaitingVerify) {
                pendingCounterPencilAwaitingVerify = false
                Log.i(TAG, "PENCIL_TAP_OK | Campo de monto detectado por evento")
            }
            val currentDigits = extractDigitsInt(inputNode.text?.toString())
            if (currentDigits != targetAmount) {
                if ((now - lastCounterTextSetAtMs) >= 120L) {
                    val setOk = writeCounterAmountToInput(inputNode, targetStr)
                    if (setOk) {
                        lastCounterTextSetAtMs = now
                        pendingCounterOfferUntilMs = now + COUNTER_OFFER_WINDOW_MS
                    }
                }
                return true
            }

            val submitNode = scanMeta.counterSubmitNode ?: scanMeta.acceptButtonNode
            if (submitNode != null && submitNode.isEnabled) {
                dispatchCounterSubmit(submitNode, usedAmount = currentDigits, tapDurationMs = tapDurationMs)
                return true
            }
            return true
        }

        val pencilNode = findRelativePencilNode(null, scanMeta)
        if (pencilNode != null) {
            if ((now - pendingCounterPencilTappedAtMs) >= 350L) {
                pendingCounterPencilTappedAtMs = now
                pendingCounterPencilAwaitingVerify = true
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
        val rawClass = node.className?.toString()?.trim().orEmpty()
        val isAccept = isAcceptKeywordNode(rawText, rawDesc)
        val isClose = isCloseKeywordNode(rawText, rawDesc)
        val isArrow = isQuickOfferArrowNode(rawText, rawDesc, rawId)
        val isPencil = isPencilCounterNode(node, rawText, rawDesc, rawId)
        val isInput = isCounterInputNode(node, rawId)
        val isSubmit = isCounterSubmitNode(node, rawText, rawDesc, rawId)
        val isExcludedKeyword = COUNTER_EXCLUDED_KEYWORDS.any { kw ->
            (!rawText.isNullOrEmpty() && rawText.contains(kw, ignoreCase = true)) ||
                (!rawDesc.isNullOrEmpty() && rawDesc.contains(kw, ignoreCase = true))
        }
        val isQuickChip = isQuickOfferChipNode(node, rawText, rawDesc)
        val looksLikeFareLabel = QUICK_FARE_TEXT_REGEX.containsMatchIn(rawText.orEmpty()) ||
            QUICK_FARE_TEXT_REGEX.containsMatchIn(rawDesc.orEmpty())

        if (meta.acceptButtonNode == null && isAccept) {
            meta.acceptButtonNode = node
            meta.acceptButtonHasFare = isAcceptWithFareNode(rawText, rawDesc)
            val acceptRect = Rect()
            node.getBoundsInScreen(acceptRect)
            if (!acceptRect.isEmpty) {
                meta.acceptButtonBounds = acceptRect
            }
        }
        if (meta.offerFareLabelBounds == null && isOfferFareLabelNode(rawText, rawDesc)) {
            val labelRect = Rect()
            node.getBoundsInScreen(labelRect)
            if (!labelRect.isEmpty) {
                meta.offerFareLabelBounds = labelRect
            }
        }
        if (meta.pencilButtonNode == null && isPencil) {
            meta.pencilButtonNode = node
        }
        if (meta.counterInputNode == null && isInput) {
            meta.counterInputNode = node
        }
        if (isSubmit) {
            val submitRect = Rect()
            node.getBoundsInScreen(submitRect)
            if (meta.counterSubmitNode == null) {
                meta.counterSubmitNode = node
            }
            if (!submitRect.isEmpty) {
                meta.counterSubmitCandidates.add(
                    ScannedNodeBounds(
                        node = node,
                        bounds = submitRect,
                        text = rawText.orEmpty(),
                        desc = rawDesc.orEmpty(),
                        viewId = rawId.orEmpty(),
                        className = rawClass
                    )
                )
            }
        }

        if (node.isEnabled && node.isVisibleToUser) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val hasBounds = !rect.isEmpty && rect.width() > 0 && rect.height() > 0

            // Registrar botones clicables anchos del modal (respaldo si Ofertar no expone texto claro)
            if (hasBounds &&
                !isClose &&
                !isExcludedKeyword &&
                !isInput &&
                !isQuickChip &&
                !isArrow &&
                !isPencil &&
                (node.isClickable || node.parent?.isClickable == true) &&
                rect.width() >= 180 &&
                rect.height() in 44..240
            ) {
                meta.modalClickableButtonCandidates.add(
                    ScannedNodeBounds(
                        node = node,
                        bounds = Rect(rect),
                        text = rawText.orEmpty(),
                        desc = rawDesc.orEmpty(),
                        viewId = rawId.orEmpty(),
                        className = rawClass
                    )
                )
            }

            // Registrar controles vecinos a ignorar (Aceptar, Cerrar, Cancelar, chips de tarifa, Enviar, EditText y textos ajenos a flecha/lápiz)
            if (hasBounds && !isArrow && !isPencil) {
                val hasNonEmptyLabel = !rawText.isNullOrEmpty() || !rawDesc.isNullOrEmpty()
                val isNeighborControl = isAccept ||
                    isClose ||
                    isExcludedKeyword ||
                    isSubmit ||
                    isInput ||
                    isQuickChip ||
                    looksLikeFareLabel ||
                    (hasNonEmptyLabel && (node.childCount == 0 || (rect.width() <= 440 && rect.height() <= 220)))
                if (isNeighborControl) {
                    meta.excludedTargetBounds.add(Rect(rect))
                    if ((isAccept || isClose || isExcludedKeyword || isSubmit || isQuickChip || looksLikeFareLabel) &&
                        node.parent?.isClickable == true
                    ) {
                        val parentRect = Rect()
                        node.parent?.getBoundsInScreen(parentRect)
                        val maxParentWidth = if (isQuickChip || looksLikeFareLabel) 380 else resources.displayMetrics.widthPixels.coerceAtLeast(1080)
                        if (!parentRect.isEmpty && parentRect.width() <= maxParentWidth && parentRect.height() <= 220) {
                            meta.excludedTargetBounds.add(parentRect)
                        }
                    }
                }
            }

            val hasActionableAncestorOrSelf = node.isClickable ||
                node.parent?.isClickable == true ||
                node.parent?.parent?.isClickable == true
            val hasNeutralText = rawText.isNullOrEmpty() && rawDesc.isNullOrEmpty()
            val isCompactIconLike = hasActionableAncestorOrSelf &&
                hasNeutralText &&
                !isAccept &&
                !isClose &&
                !isExcludedKeyword &&
                !isArrow &&
                !isSubmit &&
                !isInput &&
                !isQuickChip &&
                !looksLikeFareLabel

            if (hasBounds && (isClose || isArrow || isQuickChip || isCompactIconLike)) {
                val item = ScannedNodeBounds(
                    node = node,
                    bounds = rect,
                    text = rawText.orEmpty(),
                    desc = rawDesc.orEmpty(),
                    viewId = rawId.orEmpty(),
                    className = rawClass
                )
                if (isClose && meta.closeButtonBounds == null) {
                    meta.closeButtonBounds = rect
                    meta.closeButtonNode = node
                }
                if (isArrow && meta.quickOfferArrowNode == null) {
                    meta.quickOfferArrowNode = item
                }
                if (isQuickChip) {
                    meta.quickOfferChips.add(item)
                } else if (isCompactIconLike && rect.width() in 16..240 && rect.height() in 16..220) {
                    meta.clickableIconCandidates.add(item)
                }
            } else if (hasBounds &&
                hasNeutralText &&
                !isAccept &&
                !isClose &&
                !isExcludedKeyword &&
                !isSubmit &&
                !isInput &&
                !isQuickChip &&
                !looksLikeFareLabel &&
                rect.width() in 16..220 &&
                rect.height() in 16..200
            ) {
                meta.visibleRectCandidates.add(
                    ScannedNodeBounds(
                        node = node,
                        bounds = rect,
                        text = rawText.orEmpty(),
                        desc = rawDesc.orEmpty(),
                        viewId = rawId.orEmpty(),
                        className = rawClass
                    )
                )
            }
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

    private fun findRelativePencilNode(
        scopeNode: AccessibilityNodeInfo?,
        meta: InDriverTreeScanMeta,
    ): AccessibilityNodeInfo? {
        val explicit = scopeNode?.let { findPencilButtonInSubtree(it) } ?: meta.pencilButtonNode
        if (explicit != null) return explicit

        val scopeBounds = if (scopeNode != null) {
            Rect().also { scopeNode.getBoundsInScreen(it) }.takeIf { !it.isEmpty }
        } else {
            null
        }
        val closeBounds = meta.closeButtonBounds
        val maxBottomAllowed = closeBounds?.let { it.top + 24 } ?: Int.MAX_VALUE

        val scopedChips = meta.quickOfferChips.filter { chip ->
            chip.bounds.bottom <= maxBottomAllowed &&
                (scopeBounds == null || (chip.bounds.centerX() in (scopeBounds.left - 12)..(scopeBounds.right + 12) &&
                    chip.bounds.centerY() in (scopeBounds.top - 12)..(scopeBounds.bottom + 12)))
        }
        val scopedCandidates = meta.clickableIconCandidates.filter { cand ->
            cand.bounds.bottom <= maxBottomAllowed &&
                (scopeBounds == null || (cand.bounds.centerX() in (scopeBounds.left - 12)..(scopeBounds.right + 12) &&
                    cand.bounds.centerY() in (scopeBounds.top - 12)..(scopeBounds.bottom + 12))) &&
                meta.excludedTargetBounds.none { excl -> cand.bounds.contains(excl) } &&
                meta.quickOfferChips.none { chip -> Rect.intersects(cand.bounds, chip.bounds) }
        }

        // 1. Buscar ícono relativo a la derecha de la fila de botones de oferta rápida y encima de "Cerrar"
        val bestChipRow = selectBestQuickOfferRow(scopedChips, closeBounds)
        if (bestChipRow.isNotEmpty()) {
            val rowTop = bestChipRow.minOf { it.bounds.top }
            val rowBottom = bestChipRow.maxOf { it.bounds.bottom }
            val rowCenterY = (rowTop + rowBottom) / 2
            val rowHeight = (rowBottom - rowTop).coerceAtLeast(48)
            val chipsRight = bestChipRow.maxOf { it.bounds.right }

            val rightMatch = scopedCandidates
                .asSequence()
                .filter { cand ->
                    cand.bounds.centerX() >= (chipsRight - 16) &&
                        abs(cand.bounds.centerY() - rowCenterY) <= (rowHeight * 1.15f).toInt() &&
                        cand.bounds.width() in 24..260 &&
                        cand.bounds.height() in 24..260 &&
                        !QUICK_FARE_TEXT_REGEX.containsMatchIn(cand.text)
                }
                .maxByOrNull { cand ->
                    val iconScore = if (cand.text.isEmpty() || cand.className.contains("Image", ignoreCase = true)) 10_000 else 0
                    iconScore + cand.bounds.centerX()
                }
            if (rightMatch != null) return rightMatch.node
        }

        // 2. Respaldo relativo sobre la banda inmediatamente encima de "Cerrar" (lado derecho)
        if (closeBounds != null) {
            val aboveCloseMatch = scopedCandidates
                .asSequence()
                .filter { cand ->
                    cand.bounds.centerY() in (closeBounds.top - 260).coerceAtLeast(0)..closeBounds.top &&
                        cand.bounds.centerX() >= closeBounds.centerX() &&
                        cand.bounds.width() in 24..220 &&
                        cand.bounds.height() in 24..220 &&
                        cand.text.isEmpty()
                }
                .maxByOrNull { it.bounds.centerX() }
            if (aboveCloseMatch != null) return aboveCloseMatch.node
        }

        return null
    }

    private fun selectBestQuickOfferRow(
        chips: List<ScannedNodeBounds>,
        closeBounds: Rect?,
    ): List<ScannedNodeBounds> {
        if (chips.isEmpty()) return emptyList()
        val rows = ArrayList<MutableList<ScannedNodeBounds>>()
        for (chip in chips) {
            val match = rows.firstOrNull { row ->
                abs(row.first().bounds.centerY() - chip.bounds.centerY()) <= 64
            }
            if (match != null) {
                match.add(chip)
            } else {
                rows.add(mutableListOf(chip))
            }
        }
        return rows.maxWithOrNull(
            compareBy<List<ScannedNodeBounds>> { it.size }
                .thenBy { row ->
                    if (closeBounds != null) row.first().bounds.centerY() else -row.first().bounds.centerY()
                }
        ).orEmpty()
    }

    private fun buildQuickChipsSignature(meta: InDriverTreeScanMeta): String {
        if (meta.quickOfferChips.isEmpty()) return ""
        return meta.quickOfferChips.joinToString("|") {
            "${it.text.ifEmpty { it.desc }}@${it.bounds.left}"
        }
    }

    private fun findQuickOfferArrowNode(meta: InDriverTreeScanMeta): ScannedNodeBounds? {
        val closeBounds = meta.closeButtonBounds
        val maxBottom = closeBounds?.let { it.top + 16 } ?: Int.MAX_VALUE
        val minTop = maxOf(
            meta.offerFareLabelBounds?.bottom ?: 0,
            meta.acceptButtonBounds?.bottom ?: 0
        )

        meta.quickOfferArrowNode?.let { explicitArrow ->
            if (explicitArrow.bounds.bottom <= maxBottom && explicitArrow.bounds.top >= (minTop - 32)) {
                return explicitArrow
            }
        }

        val scopedChips = meta.quickOfferChips.filter {
            it.bounds.bottom <= maxBottom && it.bounds.top >= (minTop - 32)
        }
        val scopedCandidates = meta.clickableIconCandidates.filter { cand ->
            cand.bounds.bottom <= maxBottom &&
                cand.bounds.top >= (minTop - 32) &&
                !QUICK_FARE_TEXT_REGEX.containsMatchIn(cand.text) &&
                !isAcceptKeywordNode(cand.text, cand.desc) &&
                !isCloseKeywordNode(cand.text, cand.desc) &&
                meta.excludedTargetBounds.none { excl -> cand.bounds.contains(excl) } &&
                meta.quickOfferChips.none { chip -> Rect.intersects(cand.bounds, chip.bounds) }
        }

        val bestChipRow = selectBestQuickOfferRow(scopedChips, closeBounds)
        if (bestChipRow.isNotEmpty()) {
            val rowTop = bestChipRow.minOf { it.bounds.top }
            val rowBottom = bestChipRow.maxOf { it.bounds.bottom }
            val rowCenterY = (rowTop + rowBottom) / 2
            val rowHeight = (rowBottom - rowTop).coerceAtLeast(48)
            val chipsRight = bestChipRow.maxOf { it.bounds.right }

            val rightMatch = scopedCandidates
                .asSequence()
                .filter { cand ->
                    cand.bounds.centerX() >= (chipsRight - 10) &&
                        abs(cand.bounds.centerY() - rowCenterY) <= (rowHeight * 1.15f).toInt() &&
                        cand.bounds.width() in 20..240 &&
                        cand.bounds.height() in 20..240
                }
                .maxByOrNull { cand ->
                    val iconScore = if (cand.text.isEmpty() || cand.className.contains("Image", ignoreCase = true)) 10_000 else 0
                    iconScore + cand.bounds.centerX()
                }
            if (rightMatch != null) return rightMatch
        }

        val screenWidth = resources.displayMetrics.widthPixels.coerceAtLeast(720)
        if (closeBounds != null) {
            val bandTop = maxOf(minTop - 16, closeBounds.top - 260).coerceAtLeast(0)
            return scopedCandidates
                .asSequence()
                .filter { cand ->
                    cand.bounds.centerY() in bandTop..closeBounds.top &&
                        cand.bounds.centerX() >= (screenWidth * 0.72f).toInt() &&
                        cand.bounds.width() in 20..220 &&
                        cand.bounds.height() in 20..220 &&
                        cand.text.isEmpty()
                }
                .maxByOrNull { it.bounds.centerX() }
        }
        return null
    }

    private fun computeQuickOfferSwipeCoords(
        meta: InDriverTreeScanMeta,
    ): Pair<Pair<Float, Float>, Pair<Float, Float>>? {
        val closeBounds = meta.closeButtonBounds
        val maxBottom = closeBounds?.let { it.top + 24 } ?: Int.MAX_VALUE
        val minTop = maxOf(
            meta.offerFareLabelBounds?.bottom ?: 0,
            meta.acceptButtonBounds?.bottom ?: 0
        )
        val chips = meta.quickOfferChips.filter { it.bounds.bottom <= maxBottom }
        val row = selectBestQuickOfferRow(chips, closeBounds)
        val arrow = meta.quickOfferArrowNode?.takeIf { it.bounds.bottom <= maxBottom }

        val screenWidth = resources.displayMetrics.widthPixels.coerceAtLeast(720)
        val longStartX = screenWidth * 0.88f
        val longEndX = screenWidth * 0.12f

        if (row.isNotEmpty()) {
            val y = row.map { it.bounds.centerY() }.average().toFloat()
            val rowRight = maxOf(row.maxOf { it.bounds.right }, arrow?.bounds?.right ?: 0).toFloat()
            val rowLeft = row.minOf { it.bounds.left }.toFloat()
            val startX = maxOf(rowRight, longStartX).coerceAtMost(screenWidth * 0.95f)
            val endX = minOf(rowLeft, longEndX).coerceAtLeast(screenWidth * 0.06f)
            if (startX > endX + 180f) {
                return (startX to y) to (endX to y)
            }
        }

        if (arrow != null) {
            val y = arrow.bounds.centerY().toFloat()
            val startX = maxOf((arrow.bounds.left - 8).toFloat(), longStartX).coerceAtMost(screenWidth * 0.95f)
            val endX = longEndX
            if (startX > endX + 180f) {
                return (startX to y) to (endX to y)
            }
        }

        if (closeBounds != null) {
            val safeTop = if (minTop > 0) minTop + 36 else 120
            val y = ((closeBounds.top - 110).coerceAtLeast(safeTop)).toFloat()
            val startX = maxOf(closeBounds.left + closeBounds.width() * 0.88f, longStartX).coerceAtMost(screenWidth * 0.95f)
            val endX = minOf(closeBounds.left + closeBounds.width() * 0.12f, longEndX).coerceAtLeast(screenWidth * 0.06f)
            if (startX > endX + 180f) {
                return (startX to y) to (endX to y)
            }
        }

        val overlayHorizY = OverlayPointerConfig.getBundle(this).profiles
            .firstOrNull { it.id == "indriver" }
            ?.horizontal?.y
            ?.takeIf { it > 0 }
            ?: BotConfig.getSettings(this).swipePointerY.takeIf { it > 0 }
        if (overlayHorizY != null) {
            val y = overlayHorizY.toFloat()
            return (longStartX to y) to (longEndX to y)
        }

        return null
    }

    private fun hasCounterOfferViewOpen(meta: InDriverTreeScanMeta, cardCount: Int): Boolean {
        if (meta.counterInputNode != null ||
            meta.counterSubmitNode != null ||
            meta.offerFareLabelBounds != null ||
            meta.pencilButtonNode != null ||
            meta.quickOfferArrowNode != null
        ) {
            return true
        }
        if (meta.acceptButtonHasFare &&
            (meta.quickOfferChips.isNotEmpty() || meta.closeButtonNode != null || meta.closeButtonBounds != null)
        ) {
            return true
        }
        if (cardCount <= 1 &&
            (meta.quickOfferChips.isNotEmpty() ||
                (meta.acceptButtonNode != null && (meta.closeButtonNode != null || meta.closeButtonBounds != null)))
        ) {
            return true
        }
        return false
    }

    private fun findCounterRectangularArea(
        meta: InDriverTreeScanMeta,
        settings: BotSettings,
        preferredNode: AccessibilityNodeInfo?,
    ): Pair<AccessibilityNodeInfo?, Rect?> {
        findQuickOfferArrowNode(meta)?.let { arrow ->
            return arrow.node to arrow.bounds
        }

        val pencil = preferredNode ?: meta.pencilButtonNode ?: findRelativePencilNode(null, meta)
        if (pencil != null) {
            val rect = Rect()
            pencil.getBoundsInScreen(rect)
            if (!rect.isEmpty) return pencil to rect
            return pencil to null
        }

        val closeBounds = meta.closeButtonBounds
        val maxBottom = closeBounds?.let { it.top + 16 } ?: Int.MAX_VALUE
        val minTop = maxOf(
            meta.offerFareLabelBounds?.bottom ?: 0,
            meta.acceptButtonBounds?.bottom ?: 0
        )
        val screenWidth = resources.displayMetrics.widthPixels.coerceAtLeast(720)

        val rightContainer = meta.clickableIconCandidates
            .asSequence()
            .filter { cand ->
                cand.bounds.bottom <= maxBottom &&
                    cand.bounds.top >= (minTop - 32) &&
                    cand.bounds.centerX() >= (screenWidth * 0.68f).toInt() &&
                    cand.bounds.width() in 20..280 &&
                    cand.bounds.height() in 20..260 &&
                    !QUICK_FARE_TEXT_REGEX.containsMatchIn(cand.text) &&
                    !isAcceptKeywordNode(cand.text, cand.desc) &&
                    !isCloseKeywordNode(cand.text, cand.desc)
            }
            .maxByOrNull { it.bounds.centerX() }
        if (rightContainer != null) {
            return rightContainer.node to rightContainer.bounds
        }

        if (settings.inDriverPencilX > 0 && settings.inDriverPencilY > 0) {
            val x = settings.inDriverPencilX
            val y = settings.inDriverPencilY
            return null to Rect(x - 24, y - 24, x + 24, y + 24)
        }

        val chips = meta.quickOfferChips.filter { it.bounds.bottom <= maxBottom }
        val row = selectBestQuickOfferRow(chips, closeBounds)
        if (row.isNotEmpty()) {
            val cy = row.map { it.bounds.centerY() }.average().roundToInt()
            val cx = (screenWidth * 0.88f).roundToInt()
            return null to Rect(cx - 24, cy - 24, cx + 24, cy + 24)
        }

        if (closeBounds != null) {
            val safeTop = if (minTop > 0) minTop + 36 else 120
            val cy = (closeBounds.top - 110).coerceAtLeast(safeTop)
            val cx = (screenWidth * 0.88f).roundToInt()
            return null to Rect(cx - 24, cy - 24, cx + 24, cy + 24)
        }

        return null to null
    }

    private fun findNodeInSameRectangularArea(
        meta: InDriverTreeScanMeta,
        targetRect: Rect?,
        areaX: Float,
        areaY: Float,
    ): AccessibilityNodeInfo? {
        fun isNearArea(rect: Rect): Boolean {
            if (targetRect != null && Rect.intersects(targetRect, rect)) return true
            return abs(rect.centerX() - areaX) <= 130f && abs(rect.centerY() - areaY) <= 130f
        }

        meta.pencilButtonNode?.let { pencil ->
            val r = Rect()
            pencil.getBoundsInScreen(r)
            if (!r.isEmpty && isNearArea(r)) return pencil
        }
        findRelativePencilNode(null, meta)?.let { pencil ->
            val r = Rect()
            pencil.getBoundsInScreen(r)
            if (!r.isEmpty && isNearArea(r)) return pencil
        }
        findQuickOfferArrowNode(meta)?.let { arrow ->
            if (isNearArea(arrow.bounds)) return arrow.node
        }
        val candidate = meta.clickableIconCandidates
            .asSequence()
            .filter { cand ->
                isNearArea(cand.bounds) &&
                    !QUICK_FARE_TEXT_REGEX.containsMatchIn(cand.text) &&
                    !isAcceptKeywordNode(cand.text, cand.desc) &&
                    !isCloseKeywordNode(cand.text, cand.desc)
            }
            .minByOrNull { abs(it.bounds.centerX() - areaX) + abs(it.bounds.centerY() - areaY) }
        return candidate?.node
    }

    private fun resolveEditableCounterRect(): Rect? {
        val bundle = OverlayPointerConfig.getBundle(this)
        val inDriverProfile = bundle.profiles.firstOrNull { it.id == "indriver" } ?: return null
        val tapState = inDriverProfile.tap
        if (!tapState.enabled) return null

        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(720)
        val screenHeight = dm.heightPixels.coerceAtLeast(1280)
        val density = dm.density
        val defaultW = (88f * density).toInt().coerceAtLeast(48)
        val defaultH = (64f * density).toInt().coerceAtLeast(48)
        val bounds = tapState.resolvedBounds(
            defaultWidth = defaultW,
            defaultHeight = defaultH,
            defaultCenterX = (screenWidth * 0.86f).toInt(),
            defaultCenterY = (screenHeight * 0.84f).toInt(),
            screenWidth = screenWidth,
            screenHeight = screenHeight
        )
        return Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)
    }

    private fun findTargetPointInsideRect(
        rect: Rect,
        meta: InDriverTreeScanMeta,
        preferPencil: Boolean,
        attemptIndex: Int = 0,
    ): Pair<AccessibilityNodeInfo?, Pair<Float, Float>?> {
        val pointerBounds = OverlayPointerBounds(rect.left, rect.top, rect.right, rect.bottom)

        val excludedBounds = ArrayList<OverlayPointerBounds>(
            meta.excludedTargetBounds.size + meta.quickOfferChips.size + 4
        )
        for (r in meta.excludedTargetBounds) {
            if (!r.isEmpty) excludedBounds.add(OverlayPointerBounds(r.left, r.top, r.right, r.bottom))
        }
        meta.acceptButtonBounds?.takeIf { !it.isEmpty }?.let {
            excludedBounds.add(OverlayPointerBounds(it.left, it.top, it.right, it.bottom))
        }
        meta.closeButtonBounds?.takeIf { !it.isEmpty }?.let {
            excludedBounds.add(OverlayPointerBounds(it.left, it.top, it.right, it.bottom))
        }
        for (chip in meta.quickOfferChips) {
            if (!chip.bounds.isEmpty) {
                excludedBounds.add(
                    OverlayPointerBounds(chip.bounds.left, chip.bounds.top, chip.bounds.right, chip.bounds.bottom)
                )
            }
        }

        val closeBounds = meta.closeButtonBounds
        val maxBottomBand = closeBounds?.let { it.top + 8 } ?: Int.MAX_VALUE
        val minTopBand = maxOf(
            meta.offerFareLabelBounds?.bottom ?: 0,
            meta.acceptButtonBounds?.bottom ?: 0
        )
        val bestChipRow = selectBestQuickOfferRow(
            meta.quickOfferChips.filter { it.bounds.bottom <= maxBottomBand },
            closeBounds
        )
        val rowHintY = bestChipRow
            .takeIf { it.isNotEmpty() }
            ?.map { it.bounds.centerY() }
            ?.average()
            ?.toFloat()
            ?.takeIf { it >= rect.top && it <= rect.bottom }
        val chipsRight = bestChipRow.maxOfOrNull { it.bounds.right } ?: 0

        fun safePointInsideIntersection(
            nodeRect: Rect,
            allowNearExcluded: Boolean,
        ): Pair<Float, Float>? {
            if (nodeRect.isEmpty) return null
            val interLeft = maxOf(rect.left, nodeRect.left)
            val interTop = maxOf(rect.top, nodeRect.top)
            val interRight = minOf(rect.right, nodeRect.right)
            val interBottom = minOf(rect.bottom, nodeRect.bottom)
            if (interRight <= interLeft || interBottom <= interTop) return null

            if (!allowNearExcluded && meta.excludedTargetBounds.any { excl -> nodeRect.contains(excl) }) {
                return null
            }

            val cx = (interLeft + interRight) / 2f
            val cy = (interTop + interBottom) / 2f
            val (clampedX, clampedY) = pointerBounds.clampPoint(cx, cy, insetPx = 3)
            if (pointerBounds.isPointSafe(clampedX, clampedY, excludedBounds, marginPx = 8)) {
                return clampedX to clampedY
            }

            val interBounds = OverlayPointerBounds(interLeft, interTop, interRight, interBottom)
            val shifted = interBounds.sampleSafePoint(
                attemptIndex = 0,
                hintY = rowHintY,
                excludedRects = excludedBounds,
                marginPx = 8,
                insetPx = 2
            )
            if (shifted != null && pointerBounds.isPointSafe(shifted.first, shifted.second, excludedBounds, marginPx = 8)) {
                return pointerBounds.clampPoint(shifted.first, shifted.second, insetPx = 2)
            }
            return null
        }

        fun checkExplicitNode(node: AccessibilityNodeInfo?): Pair<AccessibilityNodeInfo?, Pair<Float, Float>?>? {
            if (node == null) return null
            val r = Rect()
            node.getBoundsInScreen(r)
            val pt = safePointInsideIntersection(r, allowNearExcluded = true) ?: return null
            return node to pt
        }

        // 1. Prioridad exclusiva al objetivo explícito (flechita en Toque 1 / lápiz en Toque 2)
        if (preferPencil) {
            checkExplicitNode(meta.pencilButtonNode)?.let { return it }
            checkExplicitNode(findRelativePencilNode(null, meta))?.let { return it }
            meta.quickOfferArrowNode?.let { arrow ->
                safePointInsideIntersection(arrow.bounds, allowNearExcluded = true)?.let { return arrow.node to it }
            }
            findQuickOfferArrowNode(meta)?.let { arrow ->
                safePointInsideIntersection(arrow.bounds, allowNearExcluded = true)?.let { return arrow.node to it }
            }
        } else {
            meta.quickOfferArrowNode?.let { arrow ->
                safePointInsideIntersection(arrow.bounds, allowNearExcluded = true)?.let { return arrow.node to it }
            }
            findQuickOfferArrowNode(meta)?.let { arrow ->
                safePointInsideIntersection(arrow.bounds, allowNearExcluded = true)?.let { return arrow.node to it }
            }
            checkExplicitNode(meta.pencilButtonNode)?.let { return it }
        }

        fun isStrictCleanIconCandidate(cand: ScannedNodeBounds): Boolean {
            if (cand.bounds.width() !in 16..220 || cand.bounds.height() !in 16..200) return false
            if (cand.text.isNotEmpty() && !isQuickOfferArrowNode(cand.text, cand.desc, cand.viewId)) return false
            if (cand.desc.isNotEmpty() &&
                !isQuickOfferArrowNode(cand.text, cand.desc, cand.viewId) &&
                !isPencilCounterNode(cand.node, cand.text, cand.desc, cand.viewId)
            ) {
                return false
            }
            if (QUICK_FARE_TEXT_REGEX.containsMatchIn(cand.text) ||
                isAcceptKeywordNode(cand.text, cand.desc) ||
                isCloseKeywordNode(cand.text, cand.desc) ||
                isCounterSubmitNode(cand.node, cand.text, cand.desc, cand.viewId) ||
                isCounterInputNode(cand.node, cand.viewId)
            ) {
                return false
            }
            if (meta.excludedTargetBounds.any { excl -> cand.bounds.contains(excl) }) return false
            if (meta.quickOfferChips.any { chip -> Rect.intersects(cand.bounds, chip.bounds) }) return false
            if (minTopBand > 0 && cand.bounds.centerY() < minTopBand - 12) return false
            if (closeBounds != null && cand.bounds.centerY() > closeBounds.top - 6) return false
            return true
        }

        fun candidateScore(cand: ScannedNodeBounds): Int {
            var score = 0
            if (rowHintY != null && abs(cand.bounds.centerY() - rowHintY) <= 72f) score += 20_000
            if (chipsRight > 0 && cand.bounds.centerX() >= chipsRight - 8) score += 15_000
            if (cand.text.isEmpty() || cand.className.contains("Image", ignoreCase = true)) score += 5_000
            score += cand.bounds.centerX()
            score -= (cand.bounds.width() * cand.bounds.height()) / 120
            return score
        }

        // 2. Íconos clicables limpios dentro del rectángulo (ignorando por completo precios, Aceptar, Cerrar y contenedores con texto)
        val iconInRect = meta.clickableIconCandidates
            .asSequence()
            .filter { cand ->
                isStrictCleanIconCandidate(cand) &&
                    safePointInsideIntersection(cand.bounds, allowNearExcluded = false) != null
            }
            .maxByOrNull { candidateScore(it) }
        if (iconInRect != null) {
            safePointInsideIntersection(iconInRect.bounds, allowNearExcluded = false)?.let {
                return iconInRect.node to it
            }
        }

        // 3. Íconos visibles sin texto dentro de la banda segura (si no hay nodo clicable directo)
        val visibleInRect = meta.visibleRectCandidates
            .asSequence()
            .filter { cand ->
                isStrictCleanIconCandidate(cand) &&
                    cand.bounds.width() <= 180 &&
                    cand.bounds.height() <= 180 &&
                    safePointInsideIntersection(cand.bounds, allowNearExcluded = false) != null
            }
            .maxByOrNull { candidateScore(it) }
        if (visibleInRect != null) {
            safePointInsideIntersection(visibleInRect.bounds, allowNearExcluded = false)?.let {
                return visibleInRect.node to it
            }
        }

        // 4. Muestreo seguro dentro del rectángulo: esquiva estrictamente todos los controles vecinos excluidos
        val sampled = pointerBounds.sampleSafePoint(
            attemptIndex = attemptIndex,
            hintY = rowHintY,
            excludedRects = excludedBounds,
            marginPx = 8,
            insetPx = 4
        )
        return null to sampled
    }

    private suspend fun dispatchTapInsideRectWithPassThrough(
        node: AccessibilityNodeInfo?,
        rect: Rect,
        x: Float,
        y: Float,
        tapDurationMs: Long,
    ): Boolean {
        val pointerBounds = OverlayPointerBounds(rect.left, rect.top, rect.right, rect.bottom)
        val (safeX, safeY) = pointerBounds.clampPoint(x, y, insetPx = 2)
        FloatingBubbleService.setAutomationPassThrough(true)
        return try {
            val tapped = RapidFireEngine.dispatchUltraFastTap(
                service = this@InDriverAccessibilityService,
                x = safeX,
                y = safeY,
                durationMs = tapDurationMs
            )
            if (!tapped && node != null) {
                clickNodeOrBounds(node, tapDurationMs)
            } else {
                tapped
            }
        } finally {
            delay(40L)
            FloatingBubbleService.setAutomationPassThrough(false)
        }
    }

    private fun hasCounterInputErrorOrRedState(
        inputNode: AccessibilityNodeInfo?,
        submitNode: AccessibilityNodeInfo?,
        texts: List<String>,
        targetAmount: Int,
        originalOffer: Int,
    ): Boolean {
        if (!inputNode?.error?.toString().isNullOrBlank()) return true
        if (submitNode != null && !submitNode.isEnabled) return true
        if (extractMaxAllowedCounterFromTexts(texts, targetAmount, originalOffer) != null) return true
        return texts.any { raw ->
            val clean = raw.trim()
            clean.isNotEmpty() && COUNTER_RED_ERROR_TEXT_REGEX.containsMatchIn(clean)
        }
    }

    private fun isOfferFareLabelNode(text: String?, desc: String?): Boolean {
        val t = text.orEmpty()
        val d = desc.orEmpty()
        return OFFER_FARE_LABEL_KEYWORDS.any { kw ->
            t.contains(kw, ignoreCase = true) || d.contains(kw, ignoreCase = true)
        }
    }

    private fun isCloseKeywordNode(text: String?, desc: String?): Boolean {
        return CLOSE_KEYWORDS.any { kw ->
            (!text.isNullOrEmpty() && text.equals(kw, ignoreCase = true)) ||
                (!desc.isNullOrEmpty() && desc.equals(kw, ignoreCase = true))
        }
    }

    private fun isQuickOfferArrowNode(text: String?, desc: String?, viewId: String?): Boolean {
        val trimmedText = text?.trim().orEmpty()
        if (trimmedText in QUICK_ROW_ARROW_TOKENS) return true
        val trimmedDesc = desc?.trim().orEmpty()
        if (trimmedDesc in QUICK_ROW_ARROW_TOKENS) return true
        if (!viewId.isNullOrEmpty() && QUICK_ROW_ARROW_ID_KEYWORDS.any { viewId.contains(it, ignoreCase = true) }) {
            return true
        }
        return false
    }

    private fun isQuickOfferChipNode(node: AccessibilityNodeInfo, text: String?, desc: String?): Boolean {
        if (!(node.isClickable || node.parent?.isClickable == true)) return false
        val value = text?.takeIf { it.isNotEmpty() } ?: desc?.takeIf { it.isNotEmpty() } ?: return false
        if (isAcceptKeywordNode(value, null) || isCloseKeywordNode(value, null)) return false
        if (COUNTER_EXCLUDED_KEYWORDS.any { value.contains(it, ignoreCase = true) }) return false
        if (PENCIL_KEYWORDS.any { value.contains(it, ignoreCase = true) }) return false
        return QUICK_FARE_TEXT_REGEX.containsMatchIn(value)
    }

    private fun isAcceptKeywordNode(text: String?, desc: String?): Boolean {
        return ACCEPT_KEYWORDS.any { kw ->
            (!text.isNullOrEmpty() && text.contains(kw, ignoreCase = true)) ||
                (!desc.isNullOrEmpty() && desc.contains(kw, ignoreCase = true))
        }
    }

    private fun isAcceptWithFareNode(text: String?, desc: String?): Boolean {
        if (!isAcceptKeywordNode(text, desc)) return false
        val combined = "${text.orEmpty()} ${desc.orEmpty()}"
        return ACCEPT_WITH_FARE_REGEX.containsMatchIn(combined)
    }

    private fun isPencilCounterNode(
        node: AccessibilityNodeInfo,
        text: String?,
        desc: String?,
        viewId: String?,
    ): Boolean {
        if (!node.isEnabled || !node.isVisibleToUser) return false
        if (isAcceptKeywordNode(text, desc) || isCloseKeywordNode(text, desc)) return false
        if (!text.isNullOrEmpty() && QUICK_FARE_TEXT_REGEX.containsMatchIn(text)) return false
        val isActionable = node.isClickable ||
            node.parent?.isClickable == true ||
            node.parent?.parent?.isClickable == true
        val matchesText = PENCIL_KEYWORDS.any { kw ->
            (!text.isNullOrEmpty() && text.contains(kw, ignoreCase = true)) ||
                (!desc.isNullOrEmpty() && desc.contains(kw, ignoreCase = true))
        }
        if (matchesText) {
            val isGenericOfferLabel = OFFER_FARE_LABEL_KEYWORDS.any { kw ->
                (!text.isNullOrEmpty() && text.equals(kw, ignoreCase = true)) ||
                    (!desc.isNullOrEmpty() && desc.equals(kw, ignoreCase = true))
            }
            if (!isGenericOfferLabel || isActionable) return true
        }
        if (!viewId.isNullOrEmpty()) {
            val excludedId = COUNTER_EXCLUDED_KEYWORDS.any { viewId.contains(it, ignoreCase = true) }
            if (!excludedId && PENCIL_VIEW_ID_KEYWORDS.any { viewId.contains(it, ignoreCase = true) }) {
                return isActionable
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
        if (node.parent?.isEnabled == false) return false
        if (isPencilCounterNode(node, text, desc, viewId)) return false
        val isExcludedText = COUNTER_EXCLUDED_KEYWORDS.any { kw ->
            (!text.isNullOrEmpty() && text.contains(kw, ignoreCase = true)) ||
                (!desc.isNullOrEmpty() && desc.contains(kw, ignoreCase = true))
        }
        if (isExcludedText) return false

        val hasActionableAncestorOrSelf = node.isClickable ||
            node.parent?.isClickable == true ||
            node.parent?.parent?.isClickable == true ||
            node.parent?.parent?.parent?.isClickable == true ||
            node.className?.toString()?.contains("Button", ignoreCase = true) == true

        val matchesSubmitText = COUNTER_SUBMIT_KEYWORDS.any { kw ->
            (!text.isNullOrEmpty() && text.contains(kw, ignoreCase = true)) ||
                (!desc.isNullOrEmpty() && desc.contains(kw, ignoreCase = true))
        }
        if (matchesSubmitText && hasActionableAncestorOrSelf) {
            return true
        }
        if (!viewId.isNullOrEmpty() && COUNTER_SUBMIT_VIEW_ID_KEYWORDS.any { viewId.contains(it, ignoreCase = true) }) {
            return hasActionableAncestorOrSelf
        }
        return false
    }

    private data class MovilWindowScan(
        val texts: List<String>,
        val screenSig: String,
        val acceptNode: AccessibilityNodeInfo?,
        val acceptNodeBounds: Rect?,
        val bottomPrimaryButtonNode: AccessibilityNodeInfo?,
        val bottomPrimaryButtonBounds: Rect?,
        val timeOptionNode: AccessibilityNodeInfo?,
    )

    private fun cancelMovilPendingAccept() {
        movilTimeCheckJob?.cancel()
        movilTimeCheckJob = null
        movilPendingAcceptScreenSig = null
    }

    private fun matchesMovilTargetPackage(configuredPkg: String, candidatePkg: String): Boolean {
        val cleanCfg = configuredPkg.trim()
        if (cleanCfg.isEmpty()) return true
        val cleanCandidate = candidatePkg.trim()
        if (cleanCandidate.isEmpty()) return false
        return if (cleanCfg.contains('.')) {
            cleanCandidate.equals(cleanCfg, ignoreCase = true)
        } else {
            cleanCandidate.contains(cleanCfg, ignoreCase = true)
        }
    }

    private fun isIgnoredMovilPackage(pkg: String): Boolean {
        return pkg.isEmpty() || pkg == packageName || pkg in TARGET_PACKAGES || pkg == SYSTEM_UI_PACKAGE
    }

    private fun collectMovilCandidateRoots(
        cfg: MovilModuleConfig,
        eventPackage: String?,
    ): List<Pair<AccessibilityNodeInfo, String>> {
        val candidates = ArrayList<Pair<AccessibilityNodeInfo, String>>(4)
        val seenRoots = ArrayList<AccessibilityNodeInfo>(4)

        val winList = runCatching { windows }.getOrNull().orEmpty()
        for (i in winList.indices.reversed()) {
            val win = winList[i]
            if (win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
            ) {
                continue
            }
            val r = win.root ?: continue
            val rPkg = r.packageName?.toString().orEmpty()
            if (isIgnoredMovilPackage(rPkg)) continue
            if (!matchesMovilTargetPackage(cfg.targetPackage, rPkg) &&
                !matchesMovilTargetPackage(cfg.targetPackage, eventPackage.orEmpty())
            ) {
                continue
            }
            if (seenRoots.none { it == r }) {
                seenRoots.add(r)
                candidates.add(r to rPkg)
            }
        }

        val activeRoot = rootInActiveWindow
        if (activeRoot != null) {
            val activePkg = activeRoot.packageName?.toString().orEmpty()
            if (!isIgnoredMovilPackage(activePkg) &&
                (matchesMovilTargetPackage(cfg.targetPackage, activePkg) ||
                    matchesMovilTargetPackage(cfg.targetPackage, eventPackage.orEmpty())) &&
                seenRoots.none { it == activeRoot }
            ) {
                candidates.add(activeRoot to activePkg)
            }
        }
        return candidates
    }

    private fun resolveMovilAcceptFallbackPoint(acceptBounds: Rect?): Pair<Float, Float> {
        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(720)
        val screenHeight = dm.heightPixels.coerceAtLeast(1280)
        if (acceptBounds != null && !acceptBounds.isEmpty && acceptBounds.centerX() > 0 && acceptBounds.centerY() > 0) {
            return acceptBounds.centerX().toFloat().coerceIn(1f, screenWidth - 1f) to
                acceptBounds.centerY().toFloat().coerceIn(1f, screenHeight - 1f)
        }
        return (screenWidth * 0.50f) to (screenHeight * 0.87f)
    }

    private fun collectClickableChildLabel(node: AccessibilityNodeInfo): String? {
        val sb = StringBuilder()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>(8)
        for (i in 0 until node.childCount.coerceAtMost(6)) {
            node.getChild(i)?.let { queue.addLast(it to 1) }
        }
        var inspected = 0
        while (queue.isNotEmpty() && inspected < 10) {
            val (child, depth) = queue.removeFirst()
            inspected++
            val ct = child.text?.toString()?.trim()
            val cd = child.contentDescription?.toString()?.trim()
            if (!ct.isNullOrEmpty()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(ct)
            } else if (!cd.isNullOrEmpty()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(cd)
            }
            if (depth < 2) {
                for (i in 0 until child.childCount.coerceAtMost(4)) {
                    child.getChild(i)?.let { queue.addLast(it to (depth + 1)) }
                }
            }
        }
        return sb.toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun dispatchMovilInvisibleTap(x: Float, y: Float, durationMs: Long): Boolean {
        if (!x.isFinite() || !y.isFinite() || x <= 0f || y <= 0f) return false
        val dm = resources.displayMetrics
        val maxW = (dm.widthPixels.coerceAtLeast(720) - 1).toFloat()
        val maxH = (dm.heightPixels.coerceAtLeast(1280) - 1).toFloat()
        val safeX = x.coerceIn(1f, maxW)
        val safeY = y.coerceIn(1f, maxH)
        val safeDuration = durationMs.coerceAtLeast(22L).coerceAtMost(45L)
        val path = Path().apply { moveTo(safeX, safeY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, safeDuration))
            .build()

        FloatingBubbleService.setAutomationPassThrough(true)
        val dispatched = runCatching {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        FloatingBubbleService.setAutomationPassThrough(false)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        FloatingBubbleService.setAutomationPassThrough(false)
                    }
                },
                null
            )
        }.getOrDefault(false)
        if (!dispatched) {
            FloatingBubbleService.setAutomationPassThrough(false)
        }
        return dispatched
    }

    private fun scanMovilWindow(
        root: AccessibilityNodeInfo,
        rootPkg: String,
        targetMinutes: Int,
    ): MovilWindowScan {
        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(720)
        val screenHeight = dm.heightPixels.coerceAtLeast(1280)
        val minButtonHeightPx = (32f * dm.density).toInt().coerceAtLeast(44)

        val texts = ArrayList<String>(48)
        var acceptNode: AccessibilityNodeInfo? = null
        var fallbackAcceptNode: AccessibilityNodeInfo? = null
        var bottomPrimaryButtonNode: AccessibilityNodeInfo? = null
        var bottomPrimaryButtonBounds: Rect? = null
        var bestBottomScore = -1
        var timeOptionNode: AccessibilityNodeInfo? = null
        var fallbackTimeOptionNode: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>(32)
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 600) {
            val node = queue.removeFirst()
            visited++
            val t = node.text?.toString()?.trim()
            val d = node.contentDescription?.toString()?.trim()
            if (!t.isNullOrEmpty()) texts.add(t)
            if (!d.isNullOrEmpty() && d != t) texts.add(d)

            if (node.isEnabled) {
                val isClickableOrButton = node.isClickable ||
                    node.className?.toString()?.contains("Button", ignoreCase = true) == true
                val combinedChildLabel = if (t.isNullOrEmpty() && d.isNullOrEmpty() && isClickableOrButton) {
                    collectClickableChildLabel(node)
                } else {
                    null
                }
                val matchT = t ?: combinedChildLabel

                if (MovilEngine.isArrivalTimeOptionMatch(t, d, targetMinutes)) {
                    if (node.isVisibleToUser && timeOptionNode == null) {
                        timeOptionNode = node
                    } else if (fallbackTimeOptionNode == null) {
                        fallbackTimeOptionNode = node
                    }
                }
                if (MovilEngine.isAcceptButtonText(matchT, d)) {
                    if (node.isVisibleToUser && acceptNode == null) {
                        acceptNode = node
                    } else if (fallbackAcceptNode == null) {
                        fallbackAcceptNode = node
                    }
                } else if (node.isVisibleToUser &&
                    isClickableOrButton &&
                    !MovilEngine.isExcludedAcceptText(matchT, d) &&
                    !MovilEngine.isArrivalTimeOptionMatch(t, d, targetMinutes)
                ) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty &&
                        rect.centerY() >= (screenHeight * 0.52f).toInt() &&
                        rect.bottom <= (screenHeight * 0.99f).toInt() &&
                        rect.width() >= (screenWidth * 0.36f).toInt() &&
                        rect.height() >= minButtonHeightPx &&
                        rect.height() <= (screenHeight * 0.24f).toInt()
                    ) {
                        val score = rect.width() + rect.centerY()
                        if (score > bestBottomScore) {
                            bestBottomScore = score
                            bottomPrimaryButtonNode = node
                            bottomPrimaryButtonBounds = rect
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.addLast(it) }
            }
        }
        val resolvedAcceptNode = acceptNode ?: fallbackAcceptNode
        val resolvedAcceptBounds = resolvedAcceptNode?.let { node ->
            Rect().also { node.getBoundsInScreen(it) }.takeIf { !it.isEmpty }
        }
        return MovilWindowScan(
            texts = texts,
            screenSig = "${rootPkg}_${texts.hashCode()}",
            acceptNode = resolvedAcceptNode,
            acceptNodeBounds = resolvedAcceptBounds,
            bottomPrimaryButtonNode = bottomPrimaryButtonNode,
            bottomPrimaryButtonBounds = bottomPrimaryButtonBounds,
            timeOptionNode = timeOptionNode ?: fallbackTimeOptionNode,
        )
    }

    private fun pickBestMovilScan(
        candidates: List<Pair<AccessibilityNodeInfo, String>>,
        cfg: MovilModuleConfig,
        now: Long,
    ): MovilWindowScan? {
        var bestScan: MovilWindowScan? = null
        var bestPriority = -1
        for ((rootNode, rootPkg) in candidates) {
            val scan = scanMovilWindow(rootNode, rootPkg, cfg.arrivalMinutes)
            if (scan.texts.isEmpty()) continue
            val priority = when {
                RapidFireEngine.containsUnavailableState(scan.texts) -> 5
                MovilEngine.hasTimeSelectionScreenContext(scan.texts) ||
                    (now < movilAwaitingTimeUntilMs &&
                        scan.timeOptionNode != null &&
                        scan.acceptNode == null &&
                        scan.bottomPrimaryButtonNode == null &&
                        !MovilEngine.hasExplicitAcceptAction(scan.texts)) -> 4
                scan.acceptNode != null -> 3
                MovilEngine.hasIncomingServiceContext(scan.texts, cfg) -> 2
                MovilEngine.isPostAcceptScreen(scan.texts) -> 1
                else -> 0
            }
            if (priority > bestPriority) {
                bestPriority = priority
                bestScan = scan
            }
        }
        return bestScan
    }

    private fun handleMovilEvent(event: AccessibilityEvent, settings: BotSettings) {
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            type != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            type != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED &&
            type != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
        ) {
            return
        }

        val cfg = settings.movilConfig
        val eventPkg = event.packageName?.toString()
        val now = System.currentTimeMillis()

        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
            cfg.targetPackage.isNotEmpty() &&
            matchesMovilTargetPackage(cfg.targetPackage, eventPkg.orEmpty())
        ) {
            val notifTexts = extractNotificationTexts(event)
            if (RapidFireEngine.containsUnavailableState(notifTexts)) {
                cancelMovilPendingAccept()
                movilAcceptCycleUntilMs = 0L
                movilAwaitingTimeUntilMs = 0L
                movilPostAcceptHoldUntilMs = now + 2000L
                reportAsync { BotConfig.updateLastOfferSummary("Móvil NO DISPONIBLE") }
                return
            }
        }

        val candidates = collectMovilCandidateRoots(cfg, eventPkg)
        if (candidates.isEmpty()) return

        val scan = pickBestMovilScan(candidates, cfg, now) ?: return

        if (RapidFireEngine.containsUnavailableState(scan.texts)) {
            cancelMovilPendingAccept()
            movilAcceptCycleUntilMs = 0L
            movilAwaitingTimeUntilMs = 0L
            movilPostAcceptHoldUntilMs = now + 2000L
            movilLastHandledSignature = scan.screenSig
            reportAsync { BotConfig.updateLastOfferSummary("Móvil NO DISPONIBLE") }
            return
        }

        val hasExplicitAccept = scan.acceptNode != null || MovilEngine.hasExplicitAcceptAction(scan.texts)
        val hasAnyAcceptTarget = hasExplicitAccept || scan.bottomPrimaryButtonNode != null
        val isTimeScreen = MovilEngine.hasTimeSelectionScreenContext(scan.texts) ||
            (now < movilAwaitingTimeUntilMs &&
                scan.timeOptionNode != null &&
                !hasAnyAcceptTarget)
        val isPostAccept = MovilEngine.isPostAcceptScreen(scan.texts)
        val screenChangedFromPendingAccept =
            movilPendingAcceptScreenSig != null && !hasAnyAcceptTarget

        // Al cambiar la pantalla tras aceptar, detener de inmediato más acciones de aceptación
        if (isTimeScreen || isPostAccept || screenChangedFromPendingAccept) {
            cancelMovilPendingAccept()
            movilAcceptCycleUntilMs = 0L
        }

        // 1) Selección automática del tiempo de llegada (2, 3, 4, 5, 6 u 8; por defecto 4)
        if (isTimeScreen) {
            val timeNode = scan.timeOptionNode ?: return
            if (scan.screenSig == movilLastHandledSignature) return
            selectMovilArrivalTime(timeNode, scan.screenSig, cfg, now)
            return
        }

        if (isPostAccept) {
            movilPostAcceptHoldUntilMs = now + MOVIL_POST_ACCEPT_HOLD_MS
            movilLastHandledSignature = scan.screenSig
            return
        }

        if (now < movilPostAcceptHoldUntilMs) return
        if (now < movilAcceptCycleUntilMs) return
        if ((now - movilLastShotMs) < 80L) return
        if (scan.screenSig == movilLastHandledSignature) return

        // 2) Evaluar reglas del panel principal (recogida máx km, modalidades y M39/portería)
        val hasIncomingContext = scan.acceptNode != null || MovilEngine.hasIncomingServiceContext(scan.texts, cfg)
        if (!hasIncomingContext) return

        val eval = MovilEngine.evaluateService(scan.texts, cfg)
        if (!eval.shouldAccept) {
            movilLastHandledSignature = scan.screenSig
            cancelMovilPendingAccept()
            movilAcceptCycleUntilMs = 0L
            Log.i(TAG, "Móvil ${eval.reason}")
            reportAsync { BotConfig.updateLastOfferSummary("Móvil • ${eval.reason}") }
            return
        }

        // 3) Disparo inmediato (0 ms): clic por nodo y respaldo por gesto silencioso dispatchGesture sin punteros
        val targetAcceptNode = scan.acceptNode ?: scan.bottomPrimaryButtonNode
        val targetBounds = scan.acceptNodeBounds ?: scan.bottomPrimaryButtonBounds
        val (fallbackX, fallbackY) = resolveMovilAcceptFallbackPoint(targetBounds)
        movilLastShotMs = now
        movilAcceptCycleUntilMs = now + 450L

        val nodeClicked = targetAcceptNode != null &&
            runCatching { RapidFireEngine.tryClickNodeOrAncestor(targetAcceptNode) }.getOrDefault(false)
        val dispatched = if (nodeClicked) {
            true
        } else {
            dispatchMovilInvisibleTap(fallbackX, fallbackY, cfg.gestureDurationMs)
        }
        if (dispatched) {
            movilPendingAcceptScreenSig = scan.screenSig
            movilAwaitingTimeUntilMs = now + MOVIL_AWAIT_TIME_WINDOW_MS
            reportMovilAccepted(eval)
            scheduleMovilPostAcceptTimeCheck(
                fallbackX = fallbackX,
                fallbackY = fallbackY,
                allowCoordinateFallback = nodeClicked
            )
        } else {
            movilAcceptCycleUntilMs = 0L
        }
    }

    private fun selectMovilArrivalTime(
        timeNode: AccessibilityNodeInfo,
        screenSig: String,
        cfg: MovilModuleConfig,
        now: Long,
    ) {
        movilLastShotMs = now
        movilLastHandledSignature = screenSig
        movilAcceptCycleUntilMs = 0L
        movilAwaitingTimeUntilMs = 0L
        movilPostAcceptHoldUntilMs = now + MOVIL_POST_ACCEPT_HOLD_MS

        val nodeClicked = runCatching { RapidFireEngine.tryClickNodeOrAncestor(timeNode) }.getOrDefault(false)
        val dispatched = if (nodeClicked) {
            true
        } else {
            val rect = Rect()
            timeNode.getBoundsInScreen(rect)
            if (!rect.isEmpty && rect.centerX() > 0 && rect.centerY() > 0) {
                dispatchMovilInvisibleTap(rect.centerX().toFloat(), rect.centerY().toFloat(), cfg.gestureDurationMs)
            } else {
                false
            }
        }
        if (dispatched) {
            val msg = "Móvil • Tiempo ${cfg.arrivalMinutes} min seleccionado"
            Log.i(TAG, msg)
            showQuickManualToast("Móvil: ${cfg.arrivalMinutes} min")
            reportAsync { BotConfig.updateLastOfferSummary(msg) }
        }
    }

    private fun reportMovilAccepted(eval: MovilEvaluation) {
        val modSummary = eval.detectedModalities.joinToString(",") { it.label }.ifEmpty { "General" }
        val m39Tag = if (eval.hasM39Porteria) " • M39" else ""
        reportAsync {
            val count = BotConfig.incrementAcceptedCount()
            BotConfig.updateLastOfferSummary("Móvil ACEPTADO ($modSummary$m39Tag) • Disparos: $count")
        }
    }

    private fun scheduleMovilPostAcceptTimeCheck(
        fallbackX: Float,
        fallbackY: Float,
        allowCoordinateFallback: Boolean,
    ) {
        movilTimeCheckJob?.cancel()
        movilTimeCheckJob = serviceScope.launch {
            var shouldRetryTap = allowCoordinateFallback
            val checkDelays = longArrayOf(MOVIL_ACCEPT_VERIFY_DELAY_MS, 70L, 110L, 160L)
            for (waitMs in checkDelays) {
                delay(waitMs)
                if (!isActive || !serviceActive || !LicenseSessionGuard.isOperationAuthorized()) return@launch
                val liveSettings = BotConfig.getSettings(this@InDriverAccessibilityService)
                if (!liveSettings.botEnabled || liveSettings.activeProfileId != BotConfig.PROFILE_MOVIL) return@launch
                val liveCfg = liveSettings.movilConfig

                val liveCandidates = collectMovilCandidateRoots(liveCfg, null)
                if (liveCandidates.isEmpty()) continue
                val liveScan = pickBestMovilScan(liveCandidates, liveCfg, System.currentTimeMillis()) ?: continue

                if (RapidFireEngine.containsUnavailableState(liveScan.texts)) {
                    movilPendingAcceptScreenSig = null
                    movilAcceptCycleUntilMs = 0L
                    movilAwaitingTimeUntilMs = 0L
                    return@launch
                }

                val hasExplicitAccept =
                    liveScan.acceptNode != null || MovilEngine.hasExplicitAcceptAction(liveScan.texts)
                val stillHasAcceptButton = hasExplicitAccept || liveScan.bottomPrimaryButtonNode != null
                val isPostAccept = MovilEngine.isPostAcceptScreen(liveScan.texts)
                val timeReady = MovilEngine.hasTimeSelectionScreenContext(liveScan.texts) ||
                    (System.currentTimeMillis() < movilAwaitingTimeUntilMs &&
                        liveScan.timeOptionNode != null &&
                        !stillHasAcceptButton)

                if (timeReady && liveScan.timeOptionNode != null && liveScan.screenSig != movilLastHandledSignature) {
                    movilPendingAcceptScreenSig = null
                    movilAcceptCycleUntilMs = 0L
                    selectMovilArrivalTime(
                        liveScan.timeOptionNode,
                        liveScan.screenSig,
                        liveCfg,
                        System.currentTimeMillis()
                    )
                    return@launch
                }

                if (isPostAccept) {
                    movilPendingAcceptScreenSig = null
                    movilAcceptCycleUntilMs = 0L
                    return@launch
                }

                if (!stillHasAcceptButton) {
                    // La pantalla ya cambió tras aceptar: detener intentos de aceptación y esperar solo minutos
                    movilPendingAcceptScreenSig = null
                    movilAcceptCycleUntilMs = 0L
                    shouldRetryTap = false
                    continue
                }

                if (shouldRetryTap && MovilEngine.evaluateService(liveScan.texts, liveCfg).shouldAccept) {
                    shouldRetryTap = false
                    val liveRetryBounds = liveScan.acceptNodeBounds ?: liveScan.bottomPrimaryButtonBounds
                    val (retryX, retryY) = if (liveRetryBounds != null) {
                        resolveMovilAcceptFallbackPoint(liveRetryBounds)
                    } else {
                        fallbackX to fallbackY
                    }
                    dispatchMovilInvisibleTap(retryX, retryY, liveCfg.gestureDurationMs)
                }
            }
            movilPendingAcceptScreenSig = null
            movilAcceptCycleUntilMs = 0L
        }
    }

    private fun handlePemilEvent(event: AccessibilityEvent, settings: BotSettings) {
        val type = event.eventType
        val now = System.currentTimeMillis()
        val cfg = settings.pemilConfig
        val keywords = RapidFireEngine.parseTriggerKeywords(cfg.triggerText)

        // 1) Aviso superior / notificación de DRIVER TU TAXI BGA / SERVICIO DISPONIBLE
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val notifTexts = extractNotificationTexts(event)
            if (notifTexts.isEmpty()) return
            if (RapidFireEngine.containsUnavailableState(notifTexts)) {
                pemilBurstJob?.cancel()
                pemilBurstInFlight = false
                pemilLockoutUntilMs = now + cfg.lockoutCooldownMs
                pemilHighPriorityArmedUntilMs = 0L
                reportAsync { BotConfig.updateLastOfferSummary("Pemil NO DISPONIBLE • Bloqueo") }
                return
            }
            val eventPkg = event.packageName?.toString()
            if (RapidFireEngine.isTopServiceAlert(notifTexts, eventPkg, cfg.targetPackage, keywords)) {
                pemilPostCaptureHoldUntilMs = 0L
                pemilLastSignature = null
                pemilHighPriorityArmedUntilMs = now + HIGH_PRIORITY_WINDOW_MS
                reportAsync { BotConfig.updateLastOfferSummary("Pemil ARMADO • Aviso DRIVER TU TAXI BGA") }
            }
            return
        }

        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }
        if (now < pemilLockoutUntilMs) {
            pemilBurstJob?.cancel()
            pemilBurstInFlight = false
            return
        }

        val root = rootInActiveWindow ?: return
        val eventPkg = event.packageName?.toString()
        val rootPkg = root.packageName?.toString().orEmpty()
        if (rootPkg == packageName || rootPkg in TARGET_PACKAGES) return

        // Recolectar textos, zonas aisladas (3 km, 5 km, 7 km, Mensaje) y nodo útil
        val texts = ArrayList<String>(48)
        val excludedBounds = ArrayList<OverlayPointerBounds>(16)
        var headBannerNode: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>(32)
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 160) {
            val node = queue.removeFirst()
            visited++
            val t = node.text?.toString()?.trim()
            val d = node.contentDescription?.toString()?.trim()
            val vid = node.viewIdResourceName?.trim()
            if (!t.isNullOrEmpty()) texts.add(t)
            if (!d.isNullOrEmpty() && d != t) texts.add(d)

            if (PemilEngine.isExcludedPemilControl(t, d, vid)) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (!r.isEmpty) {
                    excludedBounds.add(OverlayPointerBounds(r.left, r.top, r.right, r.bottom))
                }
                val parent = node.parent
                if (parent != null && parent.isClickable) {
                    val pr = Rect()
                    parent.getBoundsInScreen(pr)
                    if (!pr.isEmpty && pr.width() <= 520 && pr.height() <= 240) {
                        excludedBounds.add(OverlayPointerBounds(pr.left, pr.top, pr.right, pr.bottom))
                    }
                }
            } else if (headBannerNode == null &&
                node.isEnabled &&
                RapidFireEngine.matchesNodeCriteria(t, d, vid, "", keywords)
            ) {
                headBannerNode = node
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.addLast(it) }
            }
        }
        if (texts.isEmpty()) return

        if (RapidFireEngine.containsUnavailableState(texts)) {
            pemilBurstJob?.cancel()
            pemilBurstInFlight = false
            pemilLockoutUntilMs = now + cfg.lockoutCooldownMs
            pemilHighPriorityArmedUntilMs = 0L
            return
        }

        // Detención inmediata si ya avanzó a pantalla posterior ("Confirmar Servicio", etc.)
        if (PemilEngine.isPostCaptureScreen(texts)) {
            if (pemilBurstInFlight || pemilBurstJob?.isActive == true) {
                pemilBurstJob?.cancel()
                pemilBurstInFlight = false
                Log.i(TAG, "PEMIL_FRENO_PANTALLA • Servicio tomado")
                reportAsync { BotConfig.updateLastOfferSummary("Pemil detenido: servicio tomado") }
            }
            pemilHighPriorityArmedUntilMs = 0L
            pemilPostCaptureHoldUntilMs = now + POST_CAPTURE_HOLD_MS
            return
        }

        // 2) Banner heads-up en SystemUI ("DRIVER TU TAXI BGA" / "SERVICIO DISPONIBLE")
        if (eventPkg == SYSTEM_UI_PACKAGE && rootPkg == SYSTEM_UI_PACKAGE) {
            if (now < pemilPostCaptureHoldUntilMs) return
            val isAlert = RapidFireEngine.isTopServiceAlert(texts, eventPkg, cfg.targetPackage, keywords)
            if (!isAlert && now >= pemilHighPriorityArmedUntilMs) return
            if ((now - pemilLastShotMs) < cfg.cooldownMs) return
            pemilHighPriorityArmedUntilMs = now + HIGH_PRIORITY_WINDOW_MS
            val bannerSig = "sysui_${texts.hashCode()}"
            if (bannerSig == pemilLastSignature) return
            pemilLastSignature = bannerSig
            pemilLastShotMs = now
            headBannerNode?.let { clickNodeOrBounds(it, cfg.gestureDurationMs) }
            return
        }

        // 3) Cuadro grande del servicio en DRIVER TU TAXI BGA / Pemil
        val pkgMatched = cfg.targetPackage.isEmpty() || RapidFireEngine.isTargetPackageMatch(cfg.targetPackage, eventPkg, rootPkg)
        if (!pkgMatched) return

        val serviceBoxOpen = PemilEngine.isPemilServiceActiveInWindow(texts, keywords) ||
            (cfg.targetPackage.isNotEmpty() && now < pemilHighPriorityArmedUntilMs)
        if (!serviceBoxOpen) return
        if (pemilBurstInFlight || pemilBurstJob?.isActive == true) return
        if (now < pemilPostCaptureHoldUntilMs) return
        if ((now - pemilLastShotMs) < cfg.cooldownMs) return

        val screenSig = "${rootPkg}_${texts.hashCode()}"
        if (screenSig == pemilLastSignature) return

        pemilLastSignature = screenSig
        pemilLastShotMs = now
        pemilHighPriorityArmedUntilMs = 0L
        pemilPostCaptureHoldUntilMs = now + POST_CAPTURE_HOLD_MS

        launchPemilBurstInLargeRect(
            cfg = cfg,
            initialExcluded = excludedBounds,
            initialScreenHash = texts.hashCode(),
            initialPackage = rootPkg,
            keywords = keywords
        )
    }

    private fun launchPemilBurstInLargeRect(
        cfg: PemilModuleConfig,
        initialExcluded: List<OverlayPointerBounds>,
        initialScreenHash: Int,
        initialPackage: String,
        keywords: List<String>,
    ) {
        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(720)
        val screenHeight = dm.heightPixels.coerceAtLeast(1280)
        val bundle = OverlayPointerConfig.getBundle(this)
        val pemilProfile = bundle.profiles.firstOrNull { it.id == BotConfig.PROFILE_PEMIL } ?: bundle.activeProfile
        val largeRect = OverlayPointerConfig.resolveProfilePointerBounds(
            profile = pemilProfile,
            kind = OverlayPointerKind.TAP,
            density = dm.density,
            screenWidth = screenWidth,
            screenHeight = screenHeight
        )

        pemilBurstJob?.cancel()
        pemilBurstInFlight = true
        pemilBurstJob = serviceScope.launch {
            var completedTaps = 0
            try {
                FloatingBubbleService.setAutomationPassThrough(true)
                delay(24L)
                for (attempt in 0 until cfg.burstTapCount) {
                    if (!isActive || !serviceActive) break
                    val liveSettings = BotConfig.getSettings(this@InDriverAccessibilityService)
                    if (!liveSettings.botEnabled || liveSettings.activeProfileId != BotConfig.PROFILE_PEMIL) break

                    var excludedNow = initialExcluded
                    if (attempt > 0) {
                        val liveRoot = rootInActiveWindow
                        val livePkg = liveRoot?.packageName?.toString().orEmpty()
                        if (liveRoot != null) {
                            val liveTexts = ArrayList<String>(40)
                            val liveExcl = ArrayList<OverlayPointerBounds>(12)
                            collectPemilLiveTextsAndExclusions(liveRoot, liveTexts, liveExcl)
                            if (RapidFireEngine.containsUnavailableState(liveTexts)) {
                                pemilLockoutUntilMs = System.currentTimeMillis() + cfg.lockoutCooldownMs
                                break
                            }
                            if (PemilEngine.isPostCaptureScreen(liveTexts) ||
                                (cfg.stopOnScreenChange &&
                                    (livePkg != initialPackage ||
                                        (liveTexts.hashCode() != initialScreenHash &&
                                            !PemilEngine.isPemilServiceActiveInWindow(liveTexts, keywords))))
                            ) {
                                Log.i(TAG, "PEMIL_FRENO_PANTALLA • Ráfaga detenida en toque ${attempt + 1}")
                                reportAsync {
                                    BotConfig.updateLastOfferSummary("Pemil tomado • freno inmediato (${completedTaps} toque/s)")
                                }
                                break
                            }
                            if (liveExcl.isNotEmpty()) excludedNow = liveExcl
                        } else if (cfg.stopOnScreenChange) {
                            break
                        }
                    }

                    val targetPt = largeRect.sampleSafePoint(
                        attemptIndex = attempt,
                        hintY = largeRect.centerY.toFloat(),
                        excludedRects = excludedNow,
                        marginPx = 12,
                        insetPx = 8
                    ) ?: largeRect.samplePoint(attemptIndex = attempt, insetPx = 8)

                    val tapOk = RapidFireEngine.dispatchUltraFastTap(
                        service = this@InDriverAccessibilityService,
                        x = targetPt.first,
                        y = targetPt.second,
                        durationMs = cfg.gestureDurationMs
                    )
                    if (tapOk) {
                        completedTaps++
                    }
                    if (attempt + 1 < cfg.burstTapCount) {
                        delay(cfg.burstIntervalMs)
                    }
                }
                if (completedTaps > 0) {
                    reportAsync {
                        val count = BotConfig.incrementAcceptedCount()
                        BotConfig.updateLastOfferSummary("Pemil Ráfaga ${completedTaps}/${cfg.burstTapCount} • Total: $count")
                    }
                }
            } finally {
                pemilBurstInFlight = false
                delay(35L)
                FloatingBubbleService.setAutomationPassThrough(false)
            }
        }
    }

    private fun collectPemilLiveTextsAndExclusions(
        root: AccessibilityNodeInfo,
        textsOut: MutableList<String>,
        excludedOut: MutableList<OverlayPointerBounds>,
    ) {
        val queue = ArrayDeque<AccessibilityNodeInfo>(24)
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 120) {
            val node = queue.removeFirst()
            visited++
            val t = node.text?.toString()?.trim()
            val d = node.contentDescription?.toString()?.trim()
            val vid = node.viewIdResourceName?.trim()
            if (!t.isNullOrEmpty()) textsOut.add(t)
            if (!d.isNullOrEmpty() && d != t) textsOut.add(d)
            if (PemilEngine.isExcludedPemilControl(t, d, vid)) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (!r.isEmpty) {
                    excludedOut.add(OverlayPointerBounds(r.left, r.top, r.right, r.bottom))
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.addLast(it) }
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

        inDriverStabilizeUntilMs = maxOf(
            inDriverStabilizeUntilMs,
            System.currentTimeMillis() + MANUAL_SWIPE_DURATION_MS + 120L
        )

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

        inDriverStabilizeUntilMs = maxOf(
            inDriverStabilizeUntilMs,
            System.currentTimeMillis() + MANUAL_SWIPE_DURATION_MS + 120L
        )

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
        val activePkg = rootInActiveWindow?.packageName?.toString()
        val isInDriverTarget = profileLabel.equals("inDriver", ignoreCase = true) || activePkg in TARGET_PACKAGES
        val targetCoords = if (isInDriverTarget) {
            val meta = rescanWindowMeta()
            if (meta != null) {
                val (_, nodePt) = findTargetPointInsideRect(rect, meta, preferPencil = false, attemptIndex = 0)
                if (nodePt == null) {
                    showQuickManualToast("ZONA_EXCLUIDA (solo flecha/lápiz)")
                    mainHandler.post { onResult(false) }
                    return false
                }
                nodePt
            } else {
                pointerBounds.clampPoint(preferX, preferY)
            }
        } else {
            pointerBounds.clampPoint(preferX, preferY)
        }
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

    private data class ScannedNodeBounds(
        val node: AccessibilityNodeInfo,
        val bounds: Rect,
        val text: String,
        val desc: String,
        val viewId: String,
        val className: String,
    )

    private class InDriverTreeScanMeta(
        var acceptButtonNode: AccessibilityNodeInfo? = null,
        var acceptButtonHasFare: Boolean = false,
        var acceptButtonBounds: Rect? = null,
        var offerFareLabelBounds: Rect? = null,
        var pencilButtonNode: AccessibilityNodeInfo? = null,
        var closeButtonNode: AccessibilityNodeInfo? = null,
        var counterInputNode: AccessibilityNodeInfo? = null,
        var counterSubmitNode: AccessibilityNodeInfo? = null,
        var closeButtonBounds: Rect? = null,
        var quickOfferArrowNode: ScannedNodeBounds? = null,
        val quickOfferChips: MutableList<ScannedNodeBounds> = ArrayList(8),
        val clickableIconCandidates: MutableList<ScannedNodeBounds> = ArrayList(16),
        val visibleRectCandidates: MutableList<ScannedNodeBounds> = ArrayList(24),
        val excludedTargetBounds: MutableList<Rect> = ArrayList(24),
        val counterSubmitCandidates: MutableList<ScannedNodeBounds> = ArrayList(8),
        val modalClickableButtonCandidates: MutableList<ScannedNodeBounds> = ArrayList(16),
        var hasUnavailableText: Boolean = false,
    )

    companion object {
        private const val TAG = "InDriverA11yService"
        private const val MAX_INDRIVER_NODES = 600
        private const val READ_COOLDOWN_MS = 60L
        private const val SAME_SCREEN_COOLDOWN_MS = 120L
        private const val EVAL_TOAST_COOLDOWN_MS = 2500L
        private const val INDRIVER_CARD_TAP_COOLDOWN_MS = 250L
        private const val INDRIVER_STEP2_WINDOW_MS = 4500L
        private const val CARD_OPEN_STABILIZE_DELAY_MS = 450L
        private const val CARD_CLOSE_STABILIZE_DELAY_MS = 350L
        private const val SIN_AB_LOAD_GRACE_MS = 400L
        private const val COUNTER_SENT_WAIT_MS = 3000L
        private const val SEEN_CARD_TTL_MS = 90_000L
        private const val COUNTER_OFFER_WINDOW_MS = 6000L
        private const val COUNTER_DUPLICATE_COOLDOWN_MS = 5000L
        private const val COUNTER_ARROW_TO_PENCIL_DELAY_MS = 2000L
        private const val MANUAL_SWIPE_DURATION_MS = 300L
        private const val DEFAULT_MANUAL_SWIPE_Y_RATIO = 0.84f
        private const val INPUT_OPEN_WAIT_MS = 300L
        private const val INPUT_OPEN_RETRY_WAIT_MS = 350L
        private const val COUNTER_SUBMIT_VERIFY_DELAY_MS = 400L
        private const val COUNTER_CAP_RETRY_DELAY_MS = 350L
        private const val KEYBOARD_HIDE_WAIT_MS = 250L
        private const val COUNTER_SUBMIT_RETRY_CHECK_MS = 400L
        private const val DUPLICATE_COOLDOWN_MS = 1800L
        private const val HIGH_PRIORITY_WINDOW_MS = 4000L
        private const val POST_CAPTURE_HOLD_MS = 2500L
        private const val DISPATCH_IN_FLIGHT_TIMEOUT_MS = 180L
        private const val MOVIL_ACCEPT_VERIFY_DELAY_MS = 55L
        private const val MOVIL_AWAIT_TIME_WINDOW_MS = 6000L
        private const val MOVIL_POST_ACCEPT_HOLD_MS = 1800L
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val UNAVAILABLE_KEYWORD = "NO DISPONIBLE"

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

        val TARGET_PACKAGES = setOf(
            "sinet.startup.inDriver",
        )

        private val ACCEPT_KEYWORDS = listOf("aceptar", "accept")
        private val ACCEPT_WITH_FARE_REGEX = Regex(
            """(?:por|for|col\$|cop|\$|€|\d[\d.,]{2,})""",
            RegexOption.IGNORE_CASE
        )
        private val CLOSE_KEYWORDS = listOf("cerrar", "close")
        private val OFFER_FARE_LABEL_KEYWORDS = listOf("ofrece tu tarifa", "ofrecer tarifa", "offer your fare")
        private val QUICK_ROW_ARROW_TOKENS = setOf(">", "›", "»", "→", "❯", "⟩")
        private val QUICK_ROW_ARROW_ID_KEYWORDS = listOf(
            "arrow", "next", "more_price", "chevron", "forward", "scroll_right", "btn_right"
        )
        private val QUICK_FARE_TEXT_REGEX = Regex(
            """^\s*(?:(?:COL\$?|COP|USD|MXN|PEN|ARS|CLP|S/|\$|€)\s*)?\d[\d.,]{2,9}\s*$""",
            RegexOption.IGNORE_CASE
        )
        private val COUNTER_CAP_HINT_REGEX = Regex(
            """(?:m[aá]x(?:imo)?|l[ií]mite|hasta|no\s+puede\s+(?:ser\s+superior\s+a|superar)|menor\s+o\s+igual\s+a|max(?:imum)?|up\s*to|cannot\s+exceed|exceeds)\s*[:\-]?\s*(?:COL\$?|COP|USD|MXN|PEN|ARS|CLP|S/|\$|€)?\s*(\d[\d.,]{2,9})(?!\s*(?:km|m\b|mts|metros))""",
            RegexOption.IGNORE_CASE
        )
        private val COUNTER_RED_ERROR_TEXT_REGEX = Regex(
            """\b(?:tarifa\s+(?:inv[aá]lida|fuera\s+de\s+rango|muy\s+alta|demasiado\s+alta)|valor\s+(?:m[aá]ximo|inv[aá]lido)|supera\s+el\s+m[aá]ximo|excede\s+el\s+l[ií]mite|no\s+puede\s+superar|l[ií]mite\s+m[aá]ximo|too\s+high|cannot\s+exceed|invalid\s+fare)\b""",
            RegexOption.IGNORE_CASE
        )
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
            "ofertar",
            "enviar oferta",
            "enviar",
            "proponer",
            "ofrecer",
            "propose",
            "hacer oferta",
            "make offer",
            "send offer",
            "send",
            "confirmar",
            "confirm",
            "listo",
            "aplicar",
            "submit",
            "hecho",
            "done"
        )
        private val COUNTER_SUBMIT_VIEW_ID_KEYWORDS = listOf(
            "send",
            "submit",
            "confirm_offer",
            "btn_offer",
            "offer_btn",
            "offer_button",
            "btn_send",
            "propose",
            "done",
            "confirm"
        )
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
