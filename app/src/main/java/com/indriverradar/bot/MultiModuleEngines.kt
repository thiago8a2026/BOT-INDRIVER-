package com.indriverradar.bot

import kotlin.math.roundToInt

enum class MovilPaymentModality(val label: String) {
    CASH("Efectivo"),
    CARD("Tarjeta de crédito"),
    NEQUI("Nequi"),
    DAVIPLATA("Daviplata"),
    PLATAFORMA_AZUL("Plataforma / Azul")
}

data class MovilModuleConfig(
    val maxPickupKm: Double = 1.5,
    val allowCash: Boolean = true,
    val allowCard: Boolean = true,
    val allowNequi: Boolean = true,
    val allowDaviplata: Boolean = true,
    val allowPlataformaAzul: Boolean = true,
    val requireM39Porteria: Boolean = false,
    val arrivalMinutes: Int = DEFAULT_ARRIVAL_MINUTES,
    val targetPackage: String = "",
    val gestureDurationMs: Long = BotConfig.DEFAULT_RAPID_GESTURE_DURATION_MS,
) {
    fun isModalityAllowed(modality: MovilPaymentModality): Boolean = when (modality) {
        MovilPaymentModality.CASH -> allowCash
        MovilPaymentModality.CARD -> allowCard
        MovilPaymentModality.NEQUI -> allowNequi
        MovilPaymentModality.DAVIPLATA -> allowDaviplata
        MovilPaymentModality.PLATAFORMA_AZUL -> allowPlataformaAzul
    }

    companion object {
        const val DEFAULT_ARRIVAL_MINUTES = 4
        val ALLOWED_ARRIVAL_MINUTES = listOf(2, 3, 4, 5, 6, 8)
    }
}

data class PemilModuleConfig(
    val targetPackage: String = "",
    val triggerText: String = DEFAULT_TRIGGER_TEXT,
    val burstTapCount: Int = DEFAULT_BURST_TAP_COUNT,
    val burstIntervalMs: Long = DEFAULT_BURST_INTERVAL_MS,
    val gestureDurationMs: Long = BotConfig.DEFAULT_RAPID_GESTURE_DURATION_MS,
    val cooldownMs: Long = BotConfig.DEFAULT_RAPID_COOLDOWN_MS,
    val lockoutCooldownMs: Long = BotConfig.DEFAULT_RAPID_LOCKOUT_MS,
    val stopOnScreenChange: Boolean = true,
) {
    companion object {
        const val DEFAULT_TRIGGER_TEXT = "DRIVER TU TAXI BGA,SERVICIO DISPONIBLE,NUEVO SERVICIO,Aceptar,Tomar"
        const val MIN_BURST_TAP_COUNT = 1
        const val MAX_BURST_TAP_COUNT = 3
        const val DEFAULT_BURST_TAP_COUNT = 2
        const val MIN_BURST_INTERVAL_MS = 15L
        const val MAX_BURST_INTERVAL_MS = 200L
        const val DEFAULT_BURST_INTERVAL_MS = 35L
    }
}

data class RapidProfileConfig(
    val targetPackage: String = "",
    val triggerText: String = "Aceptar,Tomar,SERVICIO DISPONIBLE",
    val triggerViewId: String = "",
    val directCoordinateMode: Boolean = false,
    val tapX: Int = 540,
    val tapY: Int = 1800,
    val gestureDurationMs: Long = BotConfig.DEFAULT_RAPID_GESTURE_DURATION_MS,
    val cooldownMs: Long = BotConfig.DEFAULT_RAPID_COOLDOWN_MS,
    val lockoutCooldownMs: Long = BotConfig.DEFAULT_RAPID_LOCKOUT_MS,
    val enableOptionalFilters: Boolean = false,
)

data class MovilEvaluation(
    val shouldAccept: Boolean,
    val reason: String,
    val detectedModalities: Set<MovilPaymentModality>,
    val hasM39Porteria: Boolean,
    val detectedPickupKm: Double?,
)

object MovilEngine {

    private val cashRegex = Regex("""\befectivo\b|\bcash\b""", RegexOption.IGNORE_CASE)
    private val cardRegex = Regex(
        """\btarjeta(?:\s+de\s+cr[eé]dito|\s+de\s+d[eé]bito)?\b|\bt\.?\s*cr[eé]dito\b|\bdat[aá]fono\b|\bcard\b|(?<!banco\s)(?<!banco\sde\s)(?<!cooperativa\s)\b(?:cr[eé]dito|d[eé]bito)\b""",
        RegexOption.IGNORE_CASE
    )
    private val nequiRegex = Regex("""\bnequi\b""", RegexOption.IGNORE_CASE)
    private val daviplataRegex = Regex("""\bdaviplata\b|\bdavi\b""", RegexOption.IGNORE_CASE)
    private val plataformaAzulRegex = Regex(
        """\bplataforma\s*(?:/|-)?\s*azul\b|\bplataforma\b|\bcorporativ[oa]\b|(?<!edificio\s)(?<!barrio\s)(?<!el\s)\bvales?\b|(?<!edificio\s)(?<!barrio\s)(?<!lago\s)(?<!cielo\s)(?<!parque\s)(?<!conjunto\s)(?<!torre\s)(?<!calle\s)(?<!carrera\s)(?<!av\s)(?<!avenida\s)(?<!casa\s)(?<!plaza\s)(?<!la\s)\bazul\b""",
        RegexOption.IGNORE_CASE
    )
    private val m39PorteriaRegex = Regex(
        """\bm\s*-?\s*39\b|\bporter[ií]a\b|\bporteria\b|(?:recargo|m\s*-?\s*39|porter[ií]a).*?1[.,]?000|1[.,]?000\s*(?:de\s*)?(?:porter[ií]a|m\s*-?\s*39|recargo)""",
        RegexOption.IGNORE_CASE
    )
    private val distanceRegex = Regex(
        """(?<!\$)~?(\d+(?:[.,]\d+)?)\s*(kil[oó]metros?|kms?|mts?|metros?|meters?|m)\b""",
        RegexOption.IGNORE_CASE
    )
    private val timeAgoPrefixRegex = Regex("""\bhace\s*$""", RegexOption.IGNORE_CASE)
    private val pickupLabelRegex = Regex(
        """\b(?:recogida|distancia(?:\s+de\s+recogida)?|pasajero|tu\s+ubicaci[oó]n|a\s+tu\s+ubicaci[oó]n|est[aá]\s+a|pickup)\b""",
        RegexOption.IGNORE_CASE
    )
    private val nonPickupDistanceRegex = Regex(
        """\b(?:trayecto|destino|recorrido|viaje\s+de|hasta\s+el\s+destino|radio)\b""",
        RegexOption.IGNORE_CASE
    )
    private val acceptKeywordRegex = Regex(
        """\b(?:aceptar(?:\s+(?:servicio|viaje))?|tomar(?:\s+(?:servicio|viaje))?|confirmar\s+servicio|accept(?:\s+(?:service|ride))?)\b|\bvoy\s+por\b""",
        RegexOption.IGNORE_CASE
    )
    private val excludedButtonRegex = Regex(
        """\b(?:cerrar|cancelar|rechazar|omitir|no\s+gracias|no\s+voy(?:\s+por)?|desconect(?:ar|arse)|conect(?:ar|arse)|mensaje|chat|llamar|close|cancel|reject)\b""",
        RegexOption.IGNORE_CASE
    )
    private val incomingServiceCueRegex = Regex(
        """\b(?:nuevo\s+servicio|servicio\s+disponible|solicitud\s+de\s+(?:viaje|servicio)|aceptar\s+servicio|tomar\s+servicio|voy\s+por|recogida)\b""",
        RegexOption.IGNORE_CASE
    )
    private val postAcceptScreenRegex = Regex(
        """\b(?:servicio\s+(?:asignado|aceptado|tomado|en\s+curso)|en\s+camino|llegu[eé]|finalizar\s+servicio|iniciar\s+viaje|cancelar\s+servicio|cliente\s+a\s+bordo)\b""",
        RegexOption.IGNORE_CASE
    )
    private val timeOptionRegex = Regex(
        """^\s*(2|3|4|5|6|8)(?:\s*min(?:utos?)?\.?)?\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val timePromptContextRegex = Regex(
        """\b(?:tiempo|llegada|minutos?|demora|en\s+cu[aá]nto)\b""",
        RegexOption.IGNORE_CASE
    )

    fun detectPaymentModalities(texts: List<String>): Set<MovilPaymentModality> {
        val detected = LinkedHashSet<MovilPaymentModality>()
        for (raw in texts) {
            if (raw.isBlank()) continue
            if (cashRegex.containsMatchIn(raw)) detected.add(MovilPaymentModality.CASH)
            if (cardRegex.containsMatchIn(raw)) detected.add(MovilPaymentModality.CARD)
            if (nequiRegex.containsMatchIn(raw)) detected.add(MovilPaymentModality.NEQUI)
            if (daviplataRegex.containsMatchIn(raw)) detected.add(MovilPaymentModality.DAVIPLATA)
            if (plataformaAzulRegex.containsMatchIn(raw)) detected.add(MovilPaymentModality.PLATAFORMA_AZUL)
        }
        return detected
    }

    fun hasM39OrPorteria(texts: List<String>): Boolean {
        return texts.any { it.isNotBlank() && m39PorteriaRegex.containsMatchIn(it) }
    }

    fun extractFirstPickupKm(texts: List<String>): Double? {
        var firstNeutralKm: Double? = null
        for (raw in texts) {
            if (raw.isBlank()) continue
            val isPickupLabeled = pickupLabelRegex.containsMatchIn(raw)
            val isNonPickupLabeled = nonPickupDistanceRegex.containsMatchIn(raw)
            if (isNonPickupLabeled && !isPickupLabeled) continue

            for (match in distanceRegex.findAll(raw)) {
                val prefixStart = (match.range.first - 12).coerceAtLeast(0)
                val prefix = raw.substring(prefixStart, match.range.first)
                if (timeAgoPrefixRegex.containsMatchIn(prefix)) continue

                val value = OfferParser.parseLocalizedNumber(match.groupValues[1]) ?: continue
                val unit = match.groupValues[2].lowercase()
                val km = if (unit.startsWith("k")) value else value / 1000.0
                if (!km.isFinite() || km < 0.0 || km > 200.0) continue

                if (isPickupLabeled) return km
                if (firstNeutralKm == null) {
                    firstNeutralKm = km
                }
            }
        }
        return firstNeutralKm
    }

    fun hasExplicitAcceptAction(texts: List<String>): Boolean {
        return texts.any { isAcceptButtonText(it, null) }
    }

    fun hasIncomingServiceContext(texts: List<String>, config: MovilModuleConfig): Boolean {
        if (texts.isEmpty() ||
            RapidFireEngine.containsUnavailableState(texts) ||
            isPostAcceptScreen(texts) ||
            hasTimeSelectionScreenContext(texts)
        ) {
            return false
        }
        if (hasExplicitAcceptAction(texts)) return true
        if (texts.any { it.isNotBlank() && incomingServiceCueRegex.containsMatchIn(it) }) return true

        val pickupKm = extractFirstPickupKm(texts)
        val hasModality = detectPaymentModalities(texts).isNotEmpty()
        val hasM39 = hasM39OrPorteria(texts)
        return pickupKm != null && (hasModality || hasM39)
    }

    fun isPostAcceptScreen(texts: List<String>): Boolean {
        if (hasTimeSelectionScreenContext(texts)) return true
        if (hasExplicitAcceptAction(texts)) return false
        return texts.any { it.isNotBlank() && postAcceptScreenRegex.containsMatchIn(it) }
    }

    fun evaluateService(texts: List<String>, config: MovilModuleConfig): MovilEvaluation {
        val modalities = detectPaymentModalities(texts)
        val hasM39 = hasM39OrPorteria(texts)
        val pickupKm = extractFirstPickupKm(texts)

        val anyModalityEnabled = config.allowCash ||
            config.allowCard ||
            config.allowNequi ||
            config.allowDaviplata ||
            config.allowPlataformaAzul
        if (!anyModalityEnabled) {
            return MovilEvaluation(
                shouldAccept = false,
                reason = "SKIP_MODALIDAD (ninguna habilitada)",
                detectedModalities = modalities,
                hasM39Porteria = hasM39,
                detectedPickupKm = pickupKm
            )
        }

        if (pickupKm != null && config.maxPickupKm.isFinite() && pickupKm > config.maxPickupKm + 1e-6) {
            return MovilEvaluation(
                shouldAccept = false,
                reason = "SKIP_PICKUP (${(pickupKm * 100.0).roundToInt() / 100.0}km > ${config.maxPickupKm}km)",
                detectedModalities = modalities,
                hasM39Porteria = hasM39,
                detectedPickupKm = pickupKm
            )
        }

        if (modalities.isNotEmpty() && modalities.none { config.isModalityAllowed(it) }) {
            val blocked = modalities.joinToString("/") { it.label }
            return MovilEvaluation(
                shouldAccept = false,
                reason = "SKIP_MODALIDAD ($blocked)",
                detectedModalities = modalities,
                hasM39Porteria = hasM39,
                detectedPickupKm = pickupKm
            )
        }

        if (config.requireM39Porteria && !hasM39) {
            return MovilEvaluation(
                shouldAccept = false,
                reason = "SKIP_M39 (sin M39/portería)",
                detectedModalities = modalities,
                hasM39Porteria = false,
                detectedPickupKm = pickupKm
            )
        }

        return MovilEvaluation(
            shouldAccept = true,
            reason = "MOVIL_OK",
            detectedModalities = modalities,
            hasM39Porteria = hasM39,
            detectedPickupKm = pickupKm
        )
    }

    fun isExcludedAcceptText(text: String?, desc: String?): Boolean {
        val combined = "${text.orEmpty()} ${desc.orEmpty()}".trim()
        if (combined.isEmpty()) return false
        return excludedButtonRegex.containsMatchIn(combined)
    }

    fun isAcceptButtonText(text: String?, desc: String?): Boolean {
        val combined = "${text.orEmpty()} ${desc.orEmpty()}".trim()
        if (combined.isEmpty() || excludedButtonRegex.containsMatchIn(combined)) return false
        return acceptKeywordRegex.containsMatchIn(combined)
    }

    fun isArrivalTimeOptionMatch(text: String?, desc: String?, targetMinutes: Int): Boolean {
        if (targetMinutes !in MovilModuleConfig.ALLOWED_ARRIVAL_MINUTES) return false
        val raw = text?.trim().orEmpty().ifEmpty { desc?.trim().orEmpty() }
        if (raw.isEmpty()) return false
        if (raw.contains("km", ignoreCase = true) || raw.contains("$") || raw.contains("col", ignoreCase = true)) {
            return false
        }
        val match = timeOptionRegex.matchEntire(raw) ?: return false
        return match.groupValues[1].toIntOrNull() == targetMinutes
    }

    fun hasTimeSelectionScreenContext(texts: List<String>): Boolean {
        var matchedAllowedCount = 0
        var hasPrompt = false
        for (t in texts) {
            if (timePromptContextRegex.containsMatchIn(t)) {
                hasPrompt = true
            }
            val m = timeOptionRegex.matchEntire(t.trim())
            if (m != null) {
                matchedAllowedCount++
            }
        }
        if (matchedAllowedCount >= 3) return true
        if (hasExplicitAcceptAction(texts)) return false
        return hasPrompt && matchedAllowedCount >= 2
    }
}

object PemilEngine {

    private val radioOptionRegex = Regex("""^\s*(?:3|5|7)\s*km\s*$|\b(?:3|5|7)\s*km\b""", RegexOption.IGNORE_CASE)
    private val messageControlRegex = Regex("""\bmensaje\b|\bchat\b|\bmessage\b""", RegexOption.IGNORE_CASE)
    private val negativeActionRegex = Regex("""\bcancelar\b|\bcerrar\b|\brechazar\b|\bno\s+disponible\b""", RegexOption.IGNORE_CASE)
    private val postCaptureScreenRegex = Regex(
        """\b(?:confirmar\s+servicio|servicio\s+(?:asignado|tomado|aceptado)|en\s+camino|llegu[eé]|finalizar\s+servicio|tiempo\s+de\s+llegada|cancelar\s+servicio|iniciar\s+viaje)\b""",
        RegexOption.IGNORE_CASE
    )
    private val serviceBoxHintRegex = Regex(
        """\b(?:driver\s+tu\s+taxi\s+bga|servicio\s+disponible|nuevo\s+servicio|tomar\s+servicio|aceptar\s+servicio)\b""",
        RegexOption.IGNORE_CASE
    )

    fun isExcludedPemilControl(text: String?, desc: String?, viewId: String?): Boolean {
        val t = text?.trim().orEmpty()
        val d = desc?.trim().orEmpty()
        val id = viewId?.trim().orEmpty()
        if (radioOptionRegex.containsMatchIn(t) || radioOptionRegex.containsMatchIn(d)) return true
        if (messageControlRegex.containsMatchIn(t) || messageControlRegex.containsMatchIn(d)) return true
        if (negativeActionRegex.containsMatchIn(t) || negativeActionRegex.containsMatchIn(d)) return true
        if (id.contains("mensaje", ignoreCase = true) ||
            id.contains("message", ignoreCase = true) ||
            id.contains("chat", ignoreCase = true) ||
            id.contains("radio", ignoreCase = true) ||
            id.contains("cancel", ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    fun isPostCaptureScreen(texts: List<String>): Boolean {
        return texts.any { it.isNotBlank() && postCaptureScreenRegex.containsMatchIn(it) }
    }

    fun isPemilServiceActiveInWindow(texts: List<String>, keywords: List<String>): Boolean {
        if (texts.isEmpty()) return false
        if (RapidFireEngine.containsUnavailableState(texts) || isPostCaptureScreen(texts)) return false
        for (raw in texts) {
            if (raw.isBlank()) continue
            if (serviceBoxHintRegex.containsMatchIn(raw)) return true
            if (keywords.any { kw -> kw.isNotBlank() && raw.contains(kw, ignoreCase = true) }) {
                return true
            }
        }
        return false
    }
}
