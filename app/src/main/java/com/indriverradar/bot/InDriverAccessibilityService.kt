package com.indriverradar.bot

import android.accessibilityservice.AccessibilityService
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceActive = true
        BotConfig.init(this)
        Log.i(TAG, "InDriverAccessibilityService conectado")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        serviceActive = false
        pendingClickJob?.cancel()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !serviceActive) return

        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }

        val settings = BotConfig.getSettings(this)
        if (!settings.botEnabled) return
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
            if (!BotConfig.getSettings(this@InDriverAccessibilityService).botEnabled) {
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

    override fun onInterrupt() {
        pendingClickJob?.cancel()
        Log.w(TAG, "InDriverAccessibilityService interrumpido")
    }

    override fun onDestroy() {
        serviceActive = false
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
