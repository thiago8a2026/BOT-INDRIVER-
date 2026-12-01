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
 * Servicio de accesibilidad encargado de leer las solicitudes visibles en inDriver,
 * validar los rangos configurados en [BotConfig] y pulsar "Aceptar" tras un retraso humano aleatorio.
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
    private var rapidDispatchInFlight: Boolean = false

    @Volatile
    private var rapidDispatchStartedAtMs: Long = 0L

    @Volatile
    private var highPriorityArmedUntilMs: Long = 0L

    @Volatile
    private var unavailableLockUntilMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceActive = true
        activeInstance = WeakReference(this)
        BotConfig.init(this)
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

        // Evita procesar o aceptar dos veces consecutivas la misma tarjeta en pantalla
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

        // Reserva la firma antes de lanzar la corrutina para evitar doble disparo en ráfaga de eventos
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

            // Verifica nuevamente que el usuario no haya apagado el bot durante el retraso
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

        // FASE 1: PRE-DISPARO mediante notificación superior ("DRIVER TU TAXI BGA" + "SERVICIO DISPONIBLE")
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val notifTexts = extractNotificationTexts(event)
            if (RapidFireEngine.isPreTriggerNotification(notifTexts)) {
                highPriorityArmedUntilMs = now + HIGH_PRIORITY_WINDOW_MS
                lastRapidSignature = null
                lastRapidShotTimestampMs = 0L
                reportAsync {
                    BotConfig.updateLastOfferSummary("Pre-disparo ARMADO: SERVICIO DISPONIBLE")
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

        // FASE 3: Respetar bloqueo no bloqueante de 30000 ms tras "NO DISPONIBLE"
        if (RapidFireEngine.isLockoutActive(now, unavailableLockUntilMs)) return

        val eventPkg = event.packageName?.toString()
        val root = rootInActiveWindow ?: return
        val rootPkg = root.packageName?.toString()

        // Captura heads-up si SystemUI renderiza la notificación como ventana emergente
        if (eventPkg == SYSTEM_UI_PACKAGE && rootPkg == SYSTEM_UI_PACKAGE) {
            val headTexts = mutableListOf<String>()
            runCatching { collectNodeTexts(root, headTexts) }
            if (RapidFireEngine.isPreTriggerNotification(headTexts)) {
                highPriorityArmedUntilMs = now + HIGH_PRIORITY_WINDOW_MS
                lastRapidSignature = null
                lastRapidShotTimestampMs = 0L
                reportAsync {
                    BotConfig.updateLastOfferSummary("Pre-disparo heads-up: SERVICIO DISPONIBLE")
                }
            }
            return
        }

        if (!RapidFireEngine.isTargetPackageMatch(settings.rapidTargetPackage, eventPkg, rootPkg)) {
            return
        }

        val keywords = RapidFireEngine.parseTriggerKeywords(settings.rapidTriggerText)
        val optionalTexts = if (settings.rapidEnableOptionalFilters) mutableListOf<String>() else null

        val scan = runCatching {
            RapidFireEngine.scanFastCaptureWindow(
                root = root,
                targetMinutes = settings.rapidTargetMinutes,
                configuredViewId = settings.rapidTriggerViewId,
                keywords = keywords,
                collectedTextsOut = optionalTexts
            )
        }.getOrNull() ?: return

        // FASE 3: Detección inmediata de estado "NO DISPONIBLE" -> bloqueo limpio de 30000 ms
        if (scan.isUnavailable) {
            unavailableLockUntilMs = now + settings.rapidLockoutCooldownMs
            highPriorityArmedUntilMs = 0L
            lastRapidSignature = null
            val lockSec = settings.rapidLockoutCooldownMs / 1000L
            reportAsync {
                BotConfig.updateLastOfferSummary("NO DISPONIBLE • Cooldown ${lockSec}s activo")
                Log.w(TAG, "Estado NO DISPONIBLE detectado. Bloqueo ${lockSec}s")
            }
            return
        }

        // Deduplicación rápida anti-rebote en milisegundos
        if (!RapidFireEngine.isCooldownElapsed(now, lastRapidShotTimestampMs, settings.rapidCooldownMs)) {
            return
        }
        if (scan.signature == lastRapidSignature) {
            return
        }

        if (optionalTexts != null && !RapidFireEngine.passesOptionalFilters(optionalTexts, settings)) {
            lastRapidSignature = scan.signature
            return
        }

        val wasPreArmed = now < highPriorityArmedUntilMs
        val durationMs = settings.rapidGestureDurationMs.coerceIn(1L, 50L)

        // FASE 2A: Si está activo el disparo directo por coordenada (X, Y), dispara DE INMEDIATO
        // y usa el nodo/botón de minutos ("3", "5", "7") o etiqueta/ID como fallback instantáneo.
        if (settings.rapidDirectCoordinateMode) {
            val tapX = settings.rapidTapX.toFloat()
            val tapY = settings.rapidTapY.toFloat()
            val fallbackNode = if (scan.isConfirmServiceScreen || wasPreArmed) {
                scan.minuteNode ?: scan.fallbackNode
            } else {
                scan.fallbackNode ?: scan.minuteNode
            }

            if (tapX > 0f && tapY > 0f) {
                rapidDispatchInFlight = true
                rapidDispatchStartedAtMs = now
                lastRapidShotTimestampMs = now
                lastRapidSignature = scan.signature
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
                                "Disparo Directo (${tapX.toInt()}, ${tapY.toInt()}) • ${durationMs}ms • Total: $count"
                            )
                        }
                    } else {
                        // Fallback instantáneo al nodo/minuto si el gesto en coordenada fue cancelado
                        fallbackClickFreshTarget(settings, keywords, durationMs, wasPreArmed)
                    }
                }
                if (dispatched) return

                rapidDispatchInFlight = false
                if (fallbackNode != null &&
                    executeImmediateNodeOrBoundsClick(fallbackNode, settings, durationMs, wasPreArmed, now, scan.signature)
                ) {
                    return
                }
                return
            }

            if (fallbackNode != null) {
                executeImmediateNodeOrBoundsClick(fallbackNode, settings, durationMs, wasPreArmed, now, scan.signature)
            }
            return
        }

        // FASE 2B: Modo por nodo — prioridad absoluta al botón de minutos ("3", "5", "7") en "Confirmar Servicio"
        val primaryNode = when {
            scan.minuteNode != null && (scan.isConfirmServiceScreen || wasPreArmed) -> scan.minuteNode
            else -> scan.fallbackNode
        } ?: return

        executeImmediateNodeOrBoundsClick(primaryNode, settings, durationMs, wasPreArmed, now, scan.signature)
    }

    private fun executeImmediateNodeOrBoundsClick(
        targetNode: AccessibilityNodeInfo,
        settings: BotSettings,
        durationMs: Long,
        wasPreArmed: Boolean,
        now: Long,
        signature: String,
    ): Boolean {
        rapidDispatchInFlight = true
        rapidDispatchStartedAtMs = now
        lastRapidShotTimestampMs = now
        lastRapidSignature = signature
        highPriorityArmedUntilMs = 0L

        // Camino crítico: clic directo por nodo en 0ms sin esperas ni logs previos
        val clicked = runCatching {
            RapidFireEngine.tryClickNodeOrAncestor(targetNode)
        }.getOrDefault(false)

        if (clicked) {
            rapidDispatchInFlight = false
            val targetLabel = targetNode.text?.toString()?.trim()?.take(20)
                ?.takeIf { it.isNotEmpty() } ?: "${settings.rapidTargetMinutes} min"
            reportAsync {
                val count = BotConfig.incrementAcceptedCount()
                BotConfig.updateLastOfferSummary(
                    "CAPTURA $targetLabel (${if (wasPreArmed) "PRE" else "DIRECTO"}) • Total: $count"
                )
                Log.i(TAG, "Servicio tomado ($targetLabel). Total: $count")
            }
            return true
        }

        val coords = RapidFireEngine.resolveNodeCenterOrFallback(
            node = targetNode,
            fallbackX = settings.rapidTapX,
            fallbackY = settings.rapidTapY
        )
        if (coords == null) {
            rapidDispatchInFlight = false
            return false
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
                        "CAPTURA ${settings.rapidTargetMinutes} min (${coords.first.toInt()}, ${coords.second.toInt()}) • ${durationMs}ms • Total: $count"
                    )
                }
            }
        }
        if (!dispatched) {
            rapidDispatchInFlight = false
        }
        return dispatched
    }

    private fun fallbackClickFreshTarget(
        settings: BotSettings,
        keywords: List<String>,
        durationMs: Long,
        wasPreArmed: Boolean,
    ) {
        val freshRoot = rootInActiveWindow ?: return
        val freshScan = runCatching {
            RapidFireEngine.scanFastCaptureWindow(
                root = freshRoot,
                targetMinutes = settings.rapidTargetMinutes,
                configuredViewId = settings.rapidTriggerViewId,
                keywords = keywords,
                collectedTextsOut = null
            )
        }.getOrNull() ?: return
        if (freshScan.isUnavailable) return

        val node = freshScan.minuteNode ?: freshScan.fallbackNode ?: return
        val clicked = runCatching { RapidFireEngine.tryClickNodeOrAncestor(node) }.getOrDefault(false)
        if (clicked) {
            reportAsync {
                val count = BotConfig.incrementAcceptedCount()
                BotConfig.updateLastOfferSummary(
                    "Fallback Nodo ${settings.rapidTargetMinutes} min (${if (wasPreArmed) "PRE" else "DIRECTO"}) • Total: $count"
                )
            }
            return
        }
        val bounds = RapidFireEngine.resolveNodeCenterOrFallback(node, fallbackX = 0, fallbackY = 0) ?: return
        RapidFireEngine.dispatchUltraFastTap(this, bounds.first, bounds.second, durationMs) { ok ->
            if (ok) {
                reportAsync {
                    val count = BotConfig.incrementAcceptedCount()
                    BotConfig.updateLastOfferSummary(
                        "Fallback Gesto ${settings.rapidTargetMinutes} min • Total: $count"
                    )
                }
            }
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
            // Si el TextView hijo no es clickable, sube por los ancestros hasta encontrar el botón clickable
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
        private const val READ_COOLDOWN_MS = 350L
        private const val SAME_SCREEN_COOLDOWN_MS = 1500L
        private const val DUPLICATE_COOLDOWN_MS = 6000L
        private const val HIGH_PRIORITY_WINDOW_MS = 10_000L
        private const val DISPATCH_IN_FLIGHT_TIMEOUT_MS = 250L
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
            return RapidFireEngine.dispatchUltraFastTap(
                service = service,
                x = x.toFloat(),
                y = y.toFloat(),
                durationMs = durationMs.coerceIn(1L, 50L),
                onResult = onResult
            )
        }

        /**
         * Lista parametrizada de paquetes objetivo.
         * Descomenta o agrega variantes regionales si tu APK de inDriver usa otro ID.
         */
        val TARGET_PACKAGES = setOf(
            "sinet.startup.inDriver",
            // "com.indriver.driver",
            // "sinet.startup.inDriver.beta",
        )

        private val ACCEPT_KEYWORDS = listOf("aceptar", "accept")
    }
}
