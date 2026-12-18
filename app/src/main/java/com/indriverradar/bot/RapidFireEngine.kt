package com.indriverradar.bot

import android.view.accessibility.AccessibilityNodeInfo

/**
 * Resultado de una única pasada sobre la notificación, tarjeta emergente o ventana actual
 * del flujo DRIVER TU TAXI BGA / Servicios Disponibles / Confirmar Servicio.
 */
data class FastCaptureScan(
    val isUnavailable: Boolean,
    val isConfirmServiceScreen: Boolean,
    val isActiveRideScreen: Boolean,
    val isAvailableListScreen: Boolean,
    val firstOpenActionNode: AccessibilityNodeInfo?,
    val signature: String,
) {
    val isPostCaptureReviewScreen: Boolean
        get() = isConfirmServiceScreen || isActiveRideScreen
}

/**
 * Motor exclusivo para el flujo DRIVER TU TAXI BGA / Servicios Disponibles / Confirmar Servicio
 * sin punteros ni ráfagas ciegas de toques:
 * - Detecta alertas "SERVICIO DISPONIBLE" / tarjetas emergentes y abre únicamente el aviso cuando procede.
 * - Detecta "Confirmar Servicio" (ej. "PRUEBAS PORVENIR") SIN pulsar "3", "5", "7" ni "RECHAZAR SERVICIO".
 * - Detecta rechazos y avisos de baneo/espera de 30s ("QUEDAS BANEADO POR 30 SEGUNDOS", "NO DISPONIBLE").
 */
object RapidFireEngine {

    private const val MAX_TREE_NODES = 120
    private const val PRE_TRIGGER_APP_TITLE = "DRIVER TU TAXI BGA"
    private const val PRE_TRIGGER_AVAILABLE = "SERVICIO DISPONIBLE"
    private const val NEW_SERVICE_HINT = "NUEVO SERVICIO"
    private const val AVAILABLE_LIST_TITLE = "SERVICIOS DISPONIBLES"
    private const val CONFIRM_SERVICE_TITLE = "CONFIRMAR SERVICIO"

    private val lockoutRegex = Regex(
        """(?:no\s+disponible|quedas\s+baneado|baneado\s+por\s+\d+|servicio\s+rechazado)""",
        RegexOption.IGNORE_CASE
    )

    private val confirmScreenRegex = Regex(
        """(?:\bconfirmar\s+servicio\b|\brechazar\s+servicio\b|en\s+cu[aá]ntos\s+minutos|tiempo\s+de\s+llegada)""",
        RegexOption.IGNORE_CASE
    )

    private val activeRideRegex = Regex(
        """\b(?:recoger\s+al\s+cliente|servicio\s+(?:asignado|aceptado|tomado|en\s+curso|confirmado)|en\s+camino|finalizar\s+servicio|iniciar\s+viaje|viaje\s+iniciado|has\s+ganado|asignado\s+a\s+ti)\b""",
        RegexOption.IGNORE_CASE
    )

    private val forbiddenActionRegex = Regex(
        """^(?:3|5|7|3\s*min(?:utos?)?|5\s*min(?:utos?)?|7\s*min(?:utos?)?|rechazar(?:\s+servicio)?|cancelar(?:\s+servicio)?|cerrar|descartar|no|volver|atr[aá]s)$""",
        RegexOption.IGNORE_CASE
    )

    private val rejectActionRegex = Regex(
        """\b(?:rechazar\s+servicio|rechazar|cancelar\s+servicio)\b""",
        RegexOption.IGNORE_CASE
    )

    fun isConfirmServiceText(text: String?): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return confirmScreenRegex.containsMatchIn(raw)
    }

    fun isActiveRideText(text: String?): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return activeRideRegex.containsMatchIn(raw)
    }

    fun isPostCaptureText(text: String?): Boolean {
        return isConfirmServiceText(text) || isActiveRideText(text)
    }

    fun isLockoutTriggerText(text: String?): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return lockoutRegex.containsMatchIn(raw)
    }

    fun isRejectActionText(text: String?): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return rejectActionRegex.containsMatchIn(raw)
    }

    fun isForbiddenAutoTapNode(nodeText: String?, nodeDesc: String?): Boolean {
        val t = nodeText?.trim().orEmpty()
        val d = nodeDesc?.trim().orEmpty()
        if (t.isNotEmpty() && (forbiddenActionRegex.matches(t) || isRejectActionText(t))) return true
        if (d.isNotEmpty() && (forbiddenActionRegex.matches(d) || isRejectActionText(d))) return true
        return false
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

    fun isDriverFlowContext(
        configuredPackage: String,
        eventPackage: String?,
        rootPackage: String?,
        texts: List<String>,
    ): Boolean {
        if (isTargetPackageMatch(configuredPackage, eventPackage, rootPackage)) return true
        if (configuredPackage.isNotBlank()) return false
        return texts.any { item ->
            item.contains(PRE_TRIGGER_APP_TITLE, ignoreCase = true) ||
                item.contains(PRE_TRIGGER_AVAILABLE, ignoreCase = true) ||
                item.contains(NEW_SERVICE_HINT, ignoreCase = true) ||
                item.contains(AVAILABLE_LIST_TITLE, ignoreCase = true) ||
                item.contains(CONFIRM_SERVICE_TITLE, ignoreCase = true) ||
                isConfirmServiceText(item) ||
                isActiveRideText(item) ||
                isLockoutTriggerText(item)
        }
    }

    /**
     * Detecta si la notificación o tarjeta emergente anuncia la llegada de un servicio disponible.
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
            if (isLockoutTriggerText(item)) return false
            if (isConfirmServiceText(item) || isActiveRideText(item)) return false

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
        }

        if (hasBrand && hasAvailable) return true
        if (fromConfiguredPkg && (hasAvailable || hasKeyword)) return true
        return hasAvailable || (hasBrand && hasKeyword)
    }

    /**
     * Evalúa notificaciones entrantes recibidas por NotificationListenerService para disparar
     * el salto automático hacia "DRIVER TU TAXI BGA".
     * Acepta textos como "SERVICIO DISPONIBLE", "Confirmar Servicio" o "NUEVO SERVICIO"
     * y bloquea explícitamente avisos de rechazo, baneo ("QUEDAS BANEADO") o "NO DISPONIBLE".
     */
    fun isIncomingNotificationServiceAlert(
        texts: List<String>,
        notificationPackage: String?,
        appLabel: String?,
        configuredTargetPackage: String,
        keywords: List<String>,
    ): Boolean {
        if (texts.isEmpty()) return false
        val pkg = notificationPackage?.trim().orEmpty()
        val configured = configuredTargetPackage.trim()
        val fromConfiguredPkg = configured.isNotEmpty() && pkg.equals(configured, ignoreCase = true)
        val labelMatchesBrand = appLabel?.contains(PRE_TRIGGER_APP_TITLE, ignoreCase = true) == true ||
            appLabel?.contains("TU TAXI BGA", ignoreCase = true) == true

        var hasBrand = labelMatchesBrand
        var hasServiceTrigger = false
        var hasActiveRideOnly = false

        for (item in texts) {
            if (item.isBlank()) continue
            if (isLockoutTriggerText(item)) return false

            if (!hasBrand && (
                    item.contains(PRE_TRIGGER_APP_TITLE, ignoreCase = true) ||
                        item.contains("TU TAXI BGA", ignoreCase = true)
                    )
            ) {
                hasBrand = true
            }

            if (item.contains(PRE_TRIGGER_AVAILABLE, ignoreCase = true) ||
                item.contains(NEW_SERVICE_HINT, ignoreCase = true) ||
                isConfirmServiceText(item) ||
                keywords.any { kw -> item.contains(kw, ignoreCase = true) }
            ) {
                hasServiceTrigger = true
            }

            if (isActiveRideText(item)) {
                hasActiveRideOnly = true
            }
        }

        if (hasActiveRideOnly && !hasServiceTrigger) return false
        if (fromConfiguredPkg && hasServiceTrigger) return true
        if (hasBrand && hasServiceTrigger) return true
        return hasServiceTrigger
    }

    fun containsUnavailableState(texts: List<String>): Boolean {
        return texts.any { isLockoutTriggerText(it) }
    }

    fun isLockoutActive(nowMs: Long, lockoutUntilMs: Long): Boolean = nowMs < lockoutUntilMs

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
        if (isForbiddenAutoTapNode(nodeText, nodeContentDesc)) return false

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
     * Escaneo único sin punteros sobre la ventana o banner:
     * - Si aparece "QUEDAS BANEADO POR 30 SEGUNDOS" / "NO DISPONIBLE" -> aborta y activa bloqueo de 30s.
     * - Si aparece "Confirmar Servicio" -> informa y NO devuelve nodo clickable para respetar decisión manual (3 / 5 / 7 / RECHAZAR).
     * - Si aparece curso/viaje activo ("Recoger al Cliente", etc.) -> frena de inmediato.
     * - Solo si hay alerta emergente de "SERVICIO DISPONIBLE" / "NUEVO SERVICIO" devuelve un único nodo válido para abrirla.
     */
    fun scanAlertWindow(
        root: AccessibilityNodeInfo,
        configuredViewId: String = "",
        keywords: List<String>,
        allowSingleCardFallback: Boolean = false,
        collectedTextsOut: MutableList<String>? = null,
    ): FastCaptureScan {
        val queue = ArrayDeque<AccessibilityNodeInfo>(32)
        queue.add(root)
        var visited = 0

        var isConfirmScreen = false
        var isActiveRide = false
        var isAvailableList = false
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

                if (isLockoutTriggerText(text)) {
                    return FastCaptureScan(
                        isUnavailable = true,
                        isConfirmServiceScreen = false,
                        isActiveRideScreen = false,
                        isAvailableListScreen = false,
                        firstOpenActionNode = null,
                        signature = "LOCKOUT"
                    )
                }
                if (isConfirmServiceText(text)) {
                    isConfirmScreen = true
                }
                if (isActiveRideText(text)) {
                    isActiveRide = true
                }
                if (text.contains(AVAILABLE_LIST_TITLE, ignoreCase = true)) {
                    isAvailableList = true
                }
            }

            if (!desc.isNullOrEmpty()) {
                if (isLockoutTriggerText(desc)) {
                    return FastCaptureScan(
                        isUnavailable = true,
                        isConfirmServiceScreen = false,
                        isActiveRideScreen = false,
                        isAvailableListScreen = false,
                        firstOpenActionNode = null,
                        signature = "LOCKOUT"
                    )
                }
                if (isConfirmServiceText(desc)) {
                    isConfirmScreen = true
                }
                if (isActiveRideText(desc)) {
                    isActiveRide = true
                }
                if (desc.contains(AVAILABLE_LIST_TITLE, ignoreCase = true)) {
                    isAvailableList = true
                }
            }

            if (!isConfirmScreen && !isActiveRide) {
                if (matchedNode == null &&
                    matchesNodeCriteria(text, desc, viewId, configuredViewId, keywords)
                ) {
                    matchedNode = current
                }

                if (allowSingleCardFallback &&
                    firstClickableNode == null &&
                    current != root &&
                    current.isClickable &&
                    current.isEnabled &&
                    !isForbiddenAutoTapNode(text, desc)
                ) {
                    firstClickableNode = current
                }
            }

            for (i in 0 until current.childCount) {
                val child = current.getChild(i) ?: continue
                queue.addLast(child)
            }
        }

        if (isConfirmScreen) {
            return FastCaptureScan(
                isUnavailable = false,
                isConfirmServiceScreen = true,
                isActiveRideScreen = false,
                isAvailableListScreen = isAvailableList,
                firstOpenActionNode = null,
                signature = "CONFIRM_SERVICE_$rollingHash"
            )
        }

        if (isActiveRide) {
            return FastCaptureScan(
                isUnavailable = false,
                isConfirmServiceScreen = false,
                isActiveRideScreen = true,
                isAvailableListScreen = false,
                firstOpenActionNode = null,
                signature = "ACTIVE_RIDE_$rollingHash"
            )
        }

        val openNode = matchedNode ?: if (allowSingleCardFallback) firstClickableNode else null
        return FastCaptureScan(
            isUnavailable = false,
            isConfirmServiceScreen = false,
            isActiveRideScreen = false,
            isAvailableListScreen = isAvailableList,
            firstOpenActionNode = openNode,
            signature = "ALERT_$rollingHash"
        )
    }

    fun tryClickNodeOrAncestor(node: AccessibilityNodeInfo): Boolean {
        var target: AccessibilityNodeInfo? = node
        var depth = 0
        while (target != null && depth < 5) {
            val t = target.text?.toString()
            val d = target.contentDescription?.toString()
            if (isForbiddenAutoTapNode(t, d)) {
                return false
            }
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
}
