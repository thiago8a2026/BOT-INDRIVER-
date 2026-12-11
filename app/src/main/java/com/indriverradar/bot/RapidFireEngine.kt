package com.indriverradar.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Resultado ligero de una única pasada rápida sobre el aviso superior o ventana inicial.
 * Sin lógica, validación ni dependencia de tiempos de llegada en pantalla posterior.
 */
data class FastCaptureScan(
    val isUnavailable: Boolean,
    val isPostCaptureReviewScreen: Boolean,
    val firstUsefulNode: AccessibilityNodeInfo?,
    val signature: String,
)

/**
 * Motor de disparo ultrarrápido por aviso superior / alerta inicial:
 * - Detecta el aviso superior ("DRIVER TU TAXI BGA" / "SERVICIO DISPONIBLE" o etiqueta de la app objetivo).
 * - Dispara en milisegundos sobre el primer botón útil o coordenada (X, Y) configurada.
 * - Ignora pantallas posteriores de revisión manual ("Confirmar Servicio") para no perseguir el flujo.
 * - Maneja bloqueo ágil configurable tras "NO DISPONIBLE" (por defecto 4000 ms).
 */
object RapidFireEngine {

    private const val MAX_TREE_NODES = 100
    private const val PRE_TRIGGER_APP_TITLE = "DRIVER TU TAXI BGA"
    private const val PRE_TRIGGER_AVAILABLE = "SERVICIO DISPONIBLE"
    private const val NEW_SERVICE_HINT = "NUEVO SERVICIO"
    private const val UNAVAILABLE_TEXT = "NO DISPONIBLE"

    private val postCaptureRegex = Regex(
        """\b(?:confirmar\s+servicio|servicio\s+(?:asignado|aceptado|tomado|en\s+curso)|en\s+camino|finalizar\s+servicio|cancelar\s+servicio|iniciar\s+viaje)\b""",
        RegexOption.IGNORE_CASE
    )
    private val distanceRegex = Regex(
        """~?\s*(\d+(?:[.,]\d+)?)\s*(kms?|mts?|metros?|meters?|m)\b""",
        RegexOption.IGNORE_CASE
    )

    fun isPostCaptureText(text: String?): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return postCaptureRegex.containsMatchIn(raw)
    }

    fun isTargetPackageMatch(
        configuredPackage: String,
        eventPackage: String?,
        rootPackage: String?,
    ): Boolean {
        val target = configuredPackage.trim()
        if (target.isEmpty()) return false
        return eventPackage == target || rootPackage == target
    }

    /**
     * Detecta si el aviso superior o alerta inicial anuncia la llegada de un servicio.
     */
    fun isTopServiceAlert(
        texts: List<String>,
        eventPackage: String?,
        configuredTargetPackage: String,
        keywords: List<String>,
    ): Boolean {
        if (texts.isEmpty()) return false
        var hasBrand = false
        var hasAvailable = false
        var hasKeyword = false

        val fromConfiguredPkg = configuredTargetPackage.isNotBlank() &&
            eventPackage == configuredTargetPackage.trim()

        for (item in texts) {
            if (item.isBlank()) continue
            if (item.contains(UNAVAILABLE_TEXT, ignoreCase = true)) return false

            if (!hasBrand && item.contains(PRE_TRIGGER_APP_TITLE, ignoreCase = true)) {
                hasBrand = true
            }
            if (!hasAvailable && (
                    item.contains(PRE_TRIGGER_AVAILABLE, ignoreCase = true) ||
                        item.contains(NEW_SERVICE_HINT, ignoreCase = true)
                    )
            ) {
                hasAvailable = true
            }
            if (!hasKeyword && keywords.any { kw -> item.contains(kw, ignoreCase = true) }) {
                hasKeyword = true
            }
            if (hasBrand && hasAvailable) return true
            if (fromConfiguredPkg && (hasAvailable || hasKeyword)) return true
        }
        return (hasBrand && hasAvailable) || (hasAvailable && hasKeyword)
    }

    fun containsUnavailableState(texts: List<String>): Boolean {
        for (item in texts) {
            if (item.contains(UNAVAILABLE_TEXT, ignoreCase = true)) return true
        }
        return false
    }

    fun isLockoutActive(nowMs: Long, lockoutUntilMs: Long): Boolean = nowMs < lockoutUntilMs

    fun isCooldownElapsed(nowMs: Long, lastShotMs: Long, cooldownMs: Long): Boolean {
        if (lastShotMs <= 0L) return true
        val safeCooldown = cooldownMs.coerceIn(
            BotConfig.MIN_RAPID_COOLDOWN_MS,
            BotConfig.MAX_RAPID_COOLDOWN_MS
        )
        return (nowMs - lastShotMs) >= safeCooldown
    }

    fun parseTriggerKeywords(rawKeywords: String): List<String> {
        return rawKeywords
            .split(',', '|', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    fun matchesNodeCriteria(
        nodeText: String?,
        nodeContentDesc: String?,
        nodeViewId: String?,
        configuredViewId: String,
        keywords: List<String>,
    ): Boolean {
        val targetId = configuredViewId.trim()
        if (targetId.isNotEmpty() && !nodeViewId.isNullOrBlank()) {
            val idMatches = nodeViewId.equals(targetId, ignoreCase = true) ||
                nodeViewId.endsWith(":id/$targetId", ignoreCase = true)
            if (idMatches) return true
        }

        if (keywords.isNotEmpty()) {
            val text = nodeText?.trim().orEmpty()
            val desc = nodeContentDesc?.trim().orEmpty()
            if (keywords.any { kw ->
                    text.contains(kw, ignoreCase = true) || desc.contains(kw, ignoreCase = true)
                }
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Escaneo de una sola pasada sobre el aviso/ventana inicial:
     * - Si aparece "NO DISPONIBLE", aborta de inmediato para aplicar el bloqueo ágil.
     * - Si aparece "Confirmar Servicio", la marca como vista posterior de revisión manual para NO perseguirla.
     * - Localiza el primer botón útil (por ID, etiqueta configurada o primer nodo clickable en alerta armada).
     */
    fun scanAlertWindow(
        root: AccessibilityNodeInfo,
        configuredViewId: String,
        keywords: List<String>,
        allowGenericClickableFallback: Boolean = false,
        collectedTextsOut: MutableList<String>? = null,
    ): FastCaptureScan {
        val queue = ArrayDeque<AccessibilityNodeInfo>(32)
        queue.add(root)
        var visited = 0

        var matchedNode: AccessibilityNodeInfo? = null
        var firstClickableNode: AccessibilityNodeInfo? = null
        var rollingHash = 17

        while (queue.isNotEmpty() && visited < MAX_TREE_NODES) {
            val current = queue.removeFirst()
            visited++

            val text = current.text?.toString()?.trim()
            val desc = current.contentDescription?.toString()?.trim()
            val viewId = current.viewIdResourceName

            if (!text.isNullOrEmpty()) {
                collectedTextsOut?.add(text)
                rollingHash = 31 * rollingHash + text.hashCode()

                if (text.contains(UNAVAILABLE_TEXT, ignoreCase = true)) {
                    return FastCaptureScan(
                        isUnavailable = true,
                        isPostCaptureReviewScreen = false,
                        firstUsefulNode = null,
                        signature = "UNAVAILABLE"
                    )
                }

                if (isPostCaptureText(text)) {
                    return FastCaptureScan(
                        isUnavailable = false,
                        isPostCaptureReviewScreen = true,
                        firstUsefulNode = null,
                        signature = "POST_REVIEW"
                    )
                }
            }

            if (!desc.isNullOrEmpty()) {
                if (desc.contains(UNAVAILABLE_TEXT, ignoreCase = true)) {
                    return FastCaptureScan(
                        isUnavailable = true,
                        isPostCaptureReviewScreen = false,
                        firstUsefulNode = null,
                        signature = "UNAVAILABLE"
                    )
                }
                if (isPostCaptureText(desc)) {
                    return FastCaptureScan(
                        isUnavailable = false,
                        isPostCaptureReviewScreen = true,
                        firstUsefulNode = null,
                        signature = "POST_REVIEW"
                    )
                }
            }

            if (matchedNode == null &&
                matchesNodeCriteria(text, desc, viewId, configuredViewId, keywords)
            ) {
                matchedNode = current
            }

            if (allowGenericClickableFallback &&
                firstClickableNode == null &&
                current != root &&
                current.isClickable &&
                current.isEnabled
            ) {
                firstClickableNode = current
            }

            for (i in 0 until current.childCount) {
                val child = current.getChild(i) ?: continue
                queue.addLast(child)
            }
        }

        val usefulNode = matchedNode ?: if (allowGenericClickableFallback) firstClickableNode else null
        return FastCaptureScan(
            isUnavailable = false,
            isPostCaptureReviewScreen = false,
            firstUsefulNode = usefulNode,
            signature = "ALERT_$rollingHash"
        )
    }

    /**
     * Evalúa filtros de rango (recogida máxima, trayecto mín/máx, tarifa mín/máx) cuando están activos.
     * Si el interruptor está desactivado (`false`), nunca bloquea avisos válidos.
     */
    fun passesOptionalFilters(collectedTexts: List<String>, settings: BotSettings): Boolean {
        if (!settings.rapidEnableOptionalFilters) return true
        val parsed = OfferParser.parseFromTexts(collectedTexts)
        if (parsed != null) {
            if (settings.maxPickupKm.isFinite() && settings.maxPickupKm > 0.0 &&
                parsed.pickupKm > settings.maxPickupKm + 1e-6
            ) {
                return false
            }
            if (!parsed.isPickupOnlyPreview && parsed.tripKm > 0.0) {
                if (settings.minTripKm.isFinite() && settings.minTripKm > 0.0 &&
                    parsed.tripKm < settings.minTripKm - 1e-6
                ) {
                    return false
                }
                if (settings.maxTripKm.isFinite() && settings.maxTripKm > 0.0 &&
                    parsed.tripKm > settings.maxTripKm + 1e-6
                ) {
                    return false
                }
            }
            if (settings.minFare.isFinite() && settings.minFare > 0.0 &&
                parsed.fare < settings.minFare - 1e-6
            ) {
                return false
            }
            if (settings.maxFare.isFinite() && settings.maxFare > 0.0 &&
                parsed.fare > settings.maxFare + 1e-6
            ) {
                return false
            }
            return true
        }
        val distancesKm = extractDistancesKmFromTexts(collectedTexts)
        if (distancesKm.isNotEmpty()) {
            val pickupKm = distancesKm[0]
            if (settings.maxPickupKm.isFinite() && settings.maxPickupKm > 0.0 &&
                pickupKm > settings.maxPickupKm + 1e-6
            ) {
                return false
            }
            if (distancesKm.size >= 2 && distancesKm[1] > 0.0) {
                val tripKm = distancesKm[1]
                if (settings.minTripKm.isFinite() && settings.minTripKm > 0.0 &&
                    tripKm < settings.minTripKm - 1e-6
                ) {
                    return false
                }
                if (settings.maxTripKm.isFinite() && settings.maxTripKm > 0.0 &&
                    tripKm > settings.maxTripKm + 1e-6
                ) {
                    return false
                }
            }
        }
        val fareOnly = OfferParser.extractFareFromTexts(collectedTexts)
        if (fareOnly != null) {
            if (settings.minFare.isFinite() && settings.minFare > 0.0 && fareOnly < settings.minFare - 1e-6) {
                return false
            }
            if (settings.maxFare.isFinite() && settings.maxFare > 0.0 && fareOnly > settings.maxFare + 1e-6) {
                return false
            }
        }
        return true
    }

    private fun extractDistancesKmFromTexts(texts: List<String>): List<Double> {
        val out = mutableListOf<Double>()
        for (raw in texts) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            for (match in distanceRegex.findAll(trimmed)) {
                val value = OfferParser.parseLocalizedNumber(match.groupValues[1]) ?: continue
                val unit = match.groupValues[2].lowercase()
                val km = if (unit.startsWith("k")) value else value / 1000.0
                if (km.isFinite() && km >= 0.0 && km <= 200.0) {
                    out.add(km)
                }
            }
        }
        return out
    }

    fun tryClickNodeOrAncestor(node: AccessibilityNodeInfo): Boolean {
        var target: AccessibilityNodeInfo? = node
        var depth = 0
        while (target != null && depth < 5) {
            if (target.isClickable && target.isEnabled) {
                if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            target = target.parent
            depth++
        }
        return false
    }

    fun buildTapGesture(x: Float, y: Float, durationMs: Long): GestureDescription? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        if (!x.isFinite() || !y.isFinite() || x < 0f || y < 0f) return null

        val safeDuration = durationMs.coerceIn(
            BotConfig.MIN_RAPID_GESTURE_DURATION_MS,
            BotConfig.MAX_RAPID_GESTURE_DURATION_MS
        )
        val path = Path().apply {
            moveTo(x, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        return GestureDescription.Builder()
            .addStroke(stroke)
            .build()
    }

    fun resolveNodeCenterOrFallback(
        node: AccessibilityNodeInfo?,
        fallbackX: Int,
        fallbackY: Int,
    ): Pair<Float, Float>? {
        if (node != null) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty && rect.centerX() > 0 && rect.centerY() > 0) {
                return rect.centerX().toFloat() to rect.centerY().toFloat()
            }
        }
        return if (fallbackX > 0 && fallbackY > 0) {
            fallbackX.toFloat() to fallbackY.toFloat()
        } else {
            null
        }
    }

    fun dispatchUltraFastTap(
        service: AccessibilityService,
        x: Float,
        y: Float,
        durationMs: Long,
        onResult: (Boolean) -> Unit = {},
    ): Boolean {
        val gesture = buildTapGesture(x, y, durationMs) ?: return false
        return runCatching {
            service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onResult(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onResult(false)
                    }
                },
                null
            )
        }.getOrDefault(false)
    }

    fun dispatchSwipeGesture(
        service: AccessibilityService,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 160L,
        onResult: (Boolean) -> Unit = {},
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        if (!startX.isFinite() || !startY.isFinite() || !endX.isFinite() || !endY.isFinite()) return false
        if (startX < 0f || startY < 0f || endX < 0f || endY < 0f) return false

        val safeDuration = durationMs.coerceIn(60L, 600L)
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        return runCatching {
            service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onResult(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        onResult(false)
                    }
                },
                null
            )
        }.getOrDefault(false)
    }
}
