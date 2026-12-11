package com.indriverradar.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Resultado ligero de una única pasada rápida sobre el aviso, lista disponible o pantalla Confirmar Servicio.
 */
data class FastCaptureScan(
    val isUnavailable: Boolean,
    val isPostCaptureReviewScreen: Boolean,
    val firstUsefulNode: AccessibilityNodeInfo?,
    val signature: String,
    val isConfirmServiceScreen: Boolean = false,
    val isAvailableListScreen: Boolean = false,
)

/**
 * Motor de disparo ultrarrápido exclusivo para P1000:
 * - Detecta el aviso superior / banner y entra en ráfaga sin demoras.
 * - En "Confirmar Servicio", prioriza el botón de tiempo de llegada configurado (3, 5 o 7 min).
 * - Freno inmediato en pantalla de servicio activo ("Recoger al Cliente", "Servicio asignado", etc.).
 * - Detecta "NO DISPONIBLE" / "QUEDAS BANEADO POR 30 SEGUNDOS" para aplicar el bloqueo configurado.
 */
object RapidFireEngine {

    private const val MAX_TREE_NODES = 120
    private const val PRE_TRIGGER_APP_TITLE = "DRIVER TU TAXI BGA"
    private const val PRE_TRIGGER_AVAILABLE = "SERVICIO DISPONIBLE"
    private const val NEW_SERVICE_HINT = "NUEVO SERVICIO"

    private val unavailableRegex = Regex(
        """\b(?:no\s+disponible|quedas\s+baneado|baneado\s+por)\b""",
        RegexOption.IGNORE_CASE
    )
    private val postCaptureRegex = Regex(
        """\b(?:recoger\s+(?:al\s+)?cliente|cliente\s+a\s+bordo|ir\s+al\s+punto|llegu[eé]\s+al\s+punto|servicio\s+(?:asignado|aceptado|tomado|en\s+curso|confirmado)|en\s+camino|finalizar\s+servicio|iniciar\s+viaje|viaje\s+iniciado|has\s+ganado|asignado\s+a\s+ti)\b""",
        RegexOption.IGNORE_CASE
    )
    private val cancelServiceRegex = Regex("""\bcancelar\s+servicio\b""", RegexOption.IGNORE_CASE)
    private val confirmServiceRegex = Regex("""\bconfirmar\s+servicio\b""", RegexOption.IGNORE_CASE)
    private val availableListRegex = Regex("""\bservicios\s+disponibles\b""", RegexOption.IGNORE_CASE)
    private val standaloneAvailableRegex = Regex("""^\s*disponible\s*$""", RegexOption.IGNORE_CASE)
    private val arrivalMinuteRegex = Regex(
        """^\s*(3|5|7)\s*(?:min(?:utos?|s)?|m|')?\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val negativeActionRegex = Regex(
        """\b(?:cancelar|rechazar|cerrar|no\s+aceptar|salir)\b""",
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

    fun isConfirmServiceText(text: String?): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return confirmServiceRegex.containsMatchIn(raw)
    }

    fun containsUnavailableText(text: String?): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return unavailableRegex.containsMatchIn(raw)
    }

    fun parseArrivalMinuteOption(text: String?, desc: String?): Int? {
        val t = text?.trim().orEmpty()
        if (t.isNotEmpty()) {
            arrivalMinuteRegex.matchEntire(t)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        }
        val d = desc?.trim().orEmpty()
        if (d.isNotEmpty()) {
            arrivalMinuteRegex.matchEntire(d)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        }
        return null
    }

    fun isNegativeActionNode(text: String?, desc: String?): Boolean {
        val combined = "${text.orEmpty()} ${desc.orEmpty()}".trim()
        return combined.isNotEmpty() && negativeActionRegex.containsMatchIn(combined)
    }

    fun isAvailableListTexts(texts: List<String>): Boolean {
        if (texts.isEmpty()) return false
        var hasListHeaderOrStatus = false
        for (item in texts) {
            val trimmed = item.trim()
            if (trimmed.isEmpty()) continue
            if (containsUnavailableText(trimmed) || isConfirmServiceText(trimmed) || isPostCaptureText(trimmed)) {
                return false
            }
            if (trimmed.contains(PRE_TRIGGER_AVAILABLE, ignoreCase = true) ||
                trimmed.contains(NEW_SERVICE_HINT, ignoreCase = true)
            ) {
                return false
            }
            if (availableListRegex.containsMatchIn(trimmed) || standaloneAvailableRegex.matches(trimmed)) {
                hasListHeaderOrStatus = true
            }
        }
        return hasListHeaderOrStatus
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
            if (containsUnavailableText(item)) return false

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
        return texts.any { containsUnavailableText(it) }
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
        if (isNegativeActionNode(nodeText, nodeContentDesc)) return false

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
     * Escaneo de una sola pasada sobre el aviso, lista disponible o "Confirmar Servicio":
     * - Si aparece "NO DISPONIBLE" o ban de 30s, aborta de inmediato para aplicar bloqueo.
     * - Si aparece la pantalla activa ("Recoger al Cliente" / "Servicio asignado"), frena de inmediato.
     * - En "Confirmar Servicio", prioriza el botón de llegada configurado (3, 5 o 7 min).
     */
    fun scanAlertWindow(
        root: AccessibilityNodeInfo,
        configuredViewId: String = "",
        keywords: List<String>,
        preferredArrivalMinutes: Int = BotConfig.DEFAULT_RAPID_ARRIVAL_MINUTES,
        allowGenericClickableFallback: Boolean = false,
        collectedTextsOut: MutableList<String>? = null,
    ): FastCaptureScan {
        val safePreferredMinutes = BotConfig.normalizeArrivalMinutes(preferredArrivalMinutes)
        val queue = ArrayDeque<AccessibilityNodeInfo>(32)
        queue.add(root)
        var visited = 0

        var preferredArrivalNode: AccessibilityNodeInfo? = null
        var fallbackArrivalNode: AccessibilityNodeInfo? = null
        var matchedNode: AccessibilityNodeInfo? = null
        var firstClickableNode: AccessibilityNodeInfo? = null
        var sawConfirmService = false
        var sawCancelService = false
        var sawAvailableListHeader = false
        var sawAlertHint = false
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

                if (containsUnavailableText(text)) {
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

                if (isConfirmServiceText(text)) sawConfirmService = true
                if (cancelServiceRegex.containsMatchIn(text)) sawCancelService = true
                if (availableListRegex.containsMatchIn(text) || standaloneAvailableRegex.matches(text)) {
                    sawAvailableListHeader = true
                }
                if (text.contains(PRE_TRIGGER_AVAILABLE, ignoreCase = true) ||
                    text.contains(NEW_SERVICE_HINT, ignoreCase = true)
                ) {
                    sawAlertHint = true
                }
            }

            if (!desc.isNullOrEmpty()) {
                if (text.isNullOrEmpty()) {
                    collectedTextsOut?.add(desc)
                    rollingHash = 31 * rollingHash + desc.hashCode()
                }
                if (containsUnavailableText(desc)) {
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
                if (isConfirmServiceText(desc)) sawConfirmService = true
                if (cancelServiceRegex.containsMatchIn(desc)) sawCancelService = true
                if (availableListRegex.containsMatchIn(desc) || standaloneAvailableRegex.matches(desc)) {
                    sawAvailableListHeader = true
                }
                if (desc.contains(PRE_TRIGGER_AVAILABLE, ignoreCase = true) ||
                    desc.contains(NEW_SERVICE_HINT, ignoreCase = true)
                ) {
                    sawAlertHint = true
                }
            }

            val negativeNode = isNegativeActionNode(text, desc)
            val arrivalMinutesOption = if (!negativeNode && current.isEnabled) {
                parseArrivalMinuteOption(text, desc)
            } else {
                null
            }
            if (arrivalMinutesOption != null) {
                if (arrivalMinutesOption == safePreferredMinutes && preferredArrivalNode == null) {
                    preferredArrivalNode = current
                } else if (fallbackArrivalNode == null) {
                    fallbackArrivalNode = current
                }
            }

            if (matchedNode == null &&
                matchesNodeCriteria(text, desc, viewId, configuredViewId, keywords)
            ) {
                matchedNode = current
            }

            if (allowGenericClickableFallback &&
                firstClickableNode == null &&
                !negativeNode &&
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

        if (sawCancelService && !sawConfirmService) {
            return FastCaptureScan(
                isUnavailable = false,
                isPostCaptureReviewScreen = true,
                firstUsefulNode = null,
                signature = "POST_REVIEW"
            )
        }

        val arrivalNode = if (sawConfirmService) {
            preferredArrivalNode ?: fallbackArrivalNode
        } else {
            null
        }
        val usefulNode = arrivalNode
            ?: matchedNode
            ?: if (allowGenericClickableFallback) firstClickableNode else null
        val isAvailableList = !sawConfirmService && !sawAlertHint && sawAvailableListHeader

        return FastCaptureScan(
            isUnavailable = false,
            isPostCaptureReviewScreen = false,
            firstUsefulNode = usefulNode,
            signature = if (sawConfirmService) "CONFIRM_$rollingHash" else "ALERT_$rollingHash",
            isConfirmServiceScreen = sawConfirmService,
            isAvailableListScreen = isAvailableList,
        )
    }

    /**
     * Evalúa únicamente la distancia de recogida máxima cuando `maxPickupKm > 0` (`0=off`).
     */
    fun passesPickupFilter(collectedTexts: List<String>, settings: BotSettings): Boolean {
        if (!settings.maxPickupKm.isFinite() || settings.maxPickupKm <= 0.0) return true
        val parsed = OfferParser.parseFromTexts(collectedTexts)
        if (parsed != null) {
            return parsed.pickupKm <= settings.maxPickupKm + 1e-6
        }
        val pickupKm = extractDistancesKmFromTexts(collectedTexts).firstOrNull()
        if (pickupKm != null && pickupKm > settings.maxPickupKm + 1e-6) {
            return false
        }
        return true
    }

    fun passesOptionalFilters(collectedTexts: List<String>, settings: BotSettings): Boolean =
        passesPickupFilter(collectedTexts, settings)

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
