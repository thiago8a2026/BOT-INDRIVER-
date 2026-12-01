package com.indriverradar.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Resultado ligero de una única pasada rápida sobre el árbol de nodos de la ventana activa.
 * Evita parseo de direcciones o distancias para capturar el servicio en el menor tiempo posible.
 */
data class FastCaptureScan(
    val isUnavailable: Boolean,
    val isConfirmServiceScreen: Boolean,
    val minuteNode: AccessibilityNodeInfo?,
    val fallbackNode: AccessibilityNodeInfo?,
    val signature: String,
)

/**
 * Motor de disparo ultrarrápido (Autotaker P1000 / Driver Tu Taxi BGA + App Externa):
 * - Fase 1: Detección instantánea de notificación superior ("DRIVER TU TAXI BGA" + "SERVICIO DISPONIBLE").
 * - Fase 2: Clic inmediato en botón de minutos ("3", "5", "7") de "Confirmar Servicio" o nodo/coordenada.
 * - Fase 3: Control no bloqueante de estado "NO DISPONIBLE" con bloqueo de ~30 segundos.
 */
object RapidFireEngine {

    private const val MAX_TREE_NODES = 140
    private const val PRE_TRIGGER_APP_TITLE = "DRIVER TU TAXI BGA"
    private const val PRE_TRIGGER_AVAILABLE = "SERVICIO DISPONIBLE"
    private const val CONFIRM_SERVICE_HEADER = "CONFIRMAR SERVICIO"
    private const val UNAVAILABLE_TEXT = "NO DISPONIBLE"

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
     * Fase 1: Detecta la notificación superior (heads-up) sin esperas ni regex costosos.
     */
    fun isPreTriggerNotification(texts: List<String>): Boolean {
        if (texts.isEmpty()) return false
        var hasBrand = false
        var hasAvailable = false
        for (item in texts) {
            if (item.isBlank()) continue
            if (!hasBrand && item.contains(PRE_TRIGGER_APP_TITLE, ignoreCase = true)) {
                hasBrand = true
            }
            if (!hasAvailable && item.contains(PRE_TRIGGER_AVAILABLE, ignoreCase = true)) {
                hasAvailable = true
            }
            if (hasBrand && hasAvailable) return true
        }
        return false
    }

    fun isLockoutActive(nowMs: Long, lockoutUntilMs: Long): Boolean = nowMs < lockoutUntilMs

    fun isCooldownElapsed(nowMs: Long, lastShotMs: Long, cooldownMs: Long): Boolean {
        if (lastShotMs <= 0L) return true
        val safeCooldown = cooldownMs.coerceAtLeast(0L)
        return (nowMs - lastShotMs) >= safeCooldown
    }

    fun parseTriggerKeywords(rawKeywords: String): List<String> {
        return rawKeywords
            .split(',', '|', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /**
     * Coincidencia estricta del botón de minutos ("3", "5", "7" o "3 min", etc.)
     * para no confundir con números de dirección o teléfonos.
     */
    fun matchesMinuteLabel(
        nodeText: String?,
        nodeContentDesc: String?,
        targetMinutes: Int,
    ): Boolean {
        return isExactMinuteToken(nodeText, targetMinutes) ||
            isExactMinuteToken(nodeContentDesc, targetMinutes)
    }

    private fun isExactMinuteToken(raw: String?, targetMinutes: Int): Boolean {
        val clean = raw?.trim()?.lowercase() ?: return false
        if (clean.isEmpty()) return false
        val num = targetMinutes.toString()
        return clean == num ||
            clean == "${num}m" ||
            clean == "$num min" ||
            clean == "$num min." ||
            clean == "$num mins" ||
            clean == "$num minuto" ||
            clean == "$num minutos"
    }

    private fun detectAnyAllowedMinute(raw: String?): Int? {
        val clean = raw?.trim()?.lowercase() ?: return null
        if (clean.isEmpty()) return null
        for (minute in BotConfig.ALLOWED_RAPID_MINUTES) {
            if (isExactMinuteToken(clean, minute)) return minute
        }
        return null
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
     * Escaneo de una sola pasada sobre los nodos visibles:
     * - Si encuentra "NO DISPONIBLE", retorna de inmediato para activar el bloqueo de 30s.
     * - Detecta "Confirmar Servicio" y localiza el botón exacto del minuto configurado (3, 5 o 7).
     * - Si se activan filtros opcionales (`enableOptionalFilters = true`), recolecta los textos
     *   sin frenar el flujo cuando están apagados (`false` por defecto).
     */
    fun scanFastCaptureWindow(
        root: AccessibilityNodeInfo,
        targetMinutes: Int,
        configuredViewId: String,
        keywords: List<String>,
        collectedTextsOut: MutableList<String>? = null,
    ): FastCaptureScan {
        val queue = ArrayDeque<AccessibilityNodeInfo>(32)
        queue.add(root)
        var visited = 0

        var hasConfirmHeader = false
        var minuteNode: AccessibilityNodeInfo? = null
        var fallbackNode: AccessibilityNodeInfo? = null
        var seenMinutesMask = 0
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

                // Fase 3: Estado NO DISPONIBLE aborta de inmediato para evitar toques inútiles
                if (text.contains(UNAVAILABLE_TEXT, ignoreCase = true)) {
                    return FastCaptureScan(
                        isUnavailable = true,
                        isConfirmServiceScreen = false,
                        minuteNode = null,
                        fallbackNode = null,
                        signature = "UNAVAILABLE"
                    )
                }

                if (!hasConfirmHeader && text.contains(CONFIRM_SERVICE_HEADER, ignoreCase = true)) {
                    hasConfirmHeader = true
                }
            }

            if (!desc.isNullOrEmpty()) {
                if (desc.contains(UNAVAILABLE_TEXT, ignoreCase = true)) {
                    return FastCaptureScan(
                        isUnavailable = true,
                        isConfirmServiceScreen = false,
                        minuteNode = null,
                        fallbackNode = null,
                        signature = "UNAVAILABLE"
                    )
                }
                if (!hasConfirmHeader && desc.contains(CONFIRM_SERVICE_HEADER, ignoreCase = true)) {
                    hasConfirmHeader = true
                }
            }

            val minuteToken = detectAnyAllowedMinute(text) ?: detectAnyAllowedMinute(desc)
            if (minuteToken != null) {
                seenMinutesMask = seenMinutesMask or (1 shl minuteToken)
                if (minuteToken == targetMinutes && minuteNode == null) {
                    minuteNode = current
                }
            }

            if (fallbackNode == null &&
                matchesNodeCriteria(text, desc, viewId, configuredViewId, keywords)
            ) {
                fallbackNode = current
            }

            for (i in 0 until current.childCount) {
                val child = current.getChild(i) ?: continue
                queue.addLast(child)
            }
        }

        val seenMinutesCount = Integer.bitCount(seenMinutesMask)
        val isConfirmScreen = hasConfirmHeader || seenMinutesCount >= 2

        return FastCaptureScan(
            isUnavailable = false,
            isConfirmServiceScreen = isConfirmScreen,
            minuteNode = minuteNode,
            fallbackNode = fallbackNode,
            signature = "${if (isConfirmScreen) 1 else 0}_${seenMinutesMask}_$rollingHash"
        )
    }

    /**
     * Hook opcional de prefiltro (DESACTIVADO por defecto).
     * Permite encender validaciones de tarifa/distancia en el futuro sin frenar la ruta crítica por defecto.
     */
    fun passesOptionalFilters(collectedTexts: List<String>, settings: BotSettings): Boolean {
        if (!settings.rapidEnableOptionalFilters) return true
        val parsed = OfferParser.parseFromTexts(collectedTexts) ?: return true
        return OfferParser.evaluate(parsed, settings).matches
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

        val safeDuration = durationMs.coerceIn(1L, 50L)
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
}
