package com.indriverradar.bot

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Etapa 1: Oferta extraída y normalizada en metros y kilómetros.
 * - totalMeters = pickupMeters + tripMeters
 * - pickupKm = pickupMeters / 1000.0, tripKm = tripMeters / 1000.0, totalKm = totalMeters / 1000.0
 * - ratePerKm = (fare / totalMeters) * 1000.0
 */
data class ParsedOffer(
    val pickupMeters: Int,
    val tripMeters: Int,
    val totalMeters: Int = pickupMeters + tripMeters,
    val fare: Double,
    val ratePerKm: Double,
    val pickupKm: Double = pickupMeters / 1000.0,
    val tripKm: Double = tripMeters / 1000.0,
    val totalKm: Double = totalMeters / 1000.0,
    val hasIntermediateStop: Boolean = false,
) {
    /** Firma determinística para evitar repetir la misma tarjeta consecutiva. */
    val signature: String
        get() = "${pickupMeters}_${tripMeters}_${fare.roundToInt()}_${if (hasIntermediateStop) 1 else 0}"
}

/**
 * Etapa 3: Resultado de rentabilidad calculada por metros y kilómetros.
 */
data class ProfitabilityMetrics(
    val totalMeters: Int,
    val totalKm: Double,
    val minRequired: Double,
    val ratePerKm: Double,
)

/**
 * Etapa 4: Decisión única de ejecución.
 */
enum class OfferAction(val auditLabel: String) {
    ACCEPT("ACCEPT"),
    COUNTER_OFFER("COUNTER"),
    REJECT("SKIP")
}

/**
 * Resultado consolidado del pipeline de 4 etapas.
 */
data class OfferEvaluation(
    val offer: ParsedOffer,
    val matches: Boolean,
    val reason: String,
    val action: OfferAction = if (matches) OfferAction.ACCEPT else OfferAction.REJECT,
    val requiredFare: Double = 0.0,
    val counterOfferAmount: Int? = null,
) {
    val minRequired: Double
        get() = requiredFare

    val decisionLabel: String
        get() = action.auditLabel
}

/**
 * Representación ligera e independiente de Android de un nodo del árbol de accesibilidad
 * para escaneo puro de tarjetas visibles en la sábana de inDriver.
 */
data class OfferNodeSnapshot(
    val nodeId: Int,
    val texts: List<String>,
    val isClickable: Boolean = false,
    val children: List<OfferNodeSnapshot> = emptyList(),
)

/**
 * Tarjeta válida detectada en la sábana junto con su evaluación.
 */
data class ScannedOfferCard(
    val nodeId: Int,
    val offer: ParsedOffer,
    val evaluation: OfferEvaluation,
)

/**
 * Evaluador de solicitudes de inDriver en 4 etapas estrictas:
 * 1. EXTRACCIÓN Y NORMALIZACIÓN (m/km a pickupMeters, tripMeters, pickupKm, tripKm, fare, hasIntermediateStop)
 * 2. FILTROS INICIALES (pickupMeters <= maxPickupMeters y política de parada intermedia)
 * 3. CÁLCULO DE RENTABILIDAD (totalMeters, totalKm, minRequired = max(serviceFloor, base * multiplier))
 * 4. EJECUCIÓN ÚNICA (ACCEPT si offer >= minRequired, COUNTER con lápiz si entra en margen, si no SKIP)
 */
object OfferParser {

    const val DEFAULT_RATE_PER_1000M = 2200.0

    // Captura distancias con unidad m/metros o km/kms (ej. "450 m", "1.7 km", "10,2 km", "800mts")
    private val distanceRegex = Regex(
        """(\d+(?:[.,]\d+)?)\s*(kms?|mts?|metros?|meters?|m)\b""",
        RegexOption.IGNORE_CASE
    )

    // Captura tarifas precedidas de símbolo/moneda ($8.800, COL$ 12.200, COP 26.180, etc.)
    private val currencyFareRegex = Regex(
        """(?:COL\$?|COP|USD|MXN|PEN|ARS|CLP|S/|\$|€)\s*([\d.,]+)""",
        RegexOption.IGNORE_CASE
    )

    // Número suelto cuando no incluye prefijo de moneda (ej. "8800" o "26.180")
    private val plainNumberRegex = Regex("""^\s*([\d.,]+)\s*$""")

    // Descarta horas ("14:35")
    private val timePattern = Regex("""\d{1,2}:\d{2}""")

    // Detecta paradas intermedias entre A y B sin falsos positivos en nombres de calles comunes
    private val intermediateStopRegex = Regex(
        """(?:^\s*(?:\+?\s*\d+\s*)?(?:paradas?|stops?|waypoints?)\b(?:\s*[:\-]|\s*$)|\b(?:parada\s+(?:intermedia|adicional|extra)|con\s+parada|incluye\s+(?:\d+\s+)?paradas?|\+\s*\d+\s*paradas?|\d+\s+paradas?|intermediate\s+stops?|extra\s+stops?|additional\s+stops?|with\s+stops?)\b)""",
        RegexOption.IGNORE_CASE
    )

    fun parseFromTexts(rawTexts: List<String>): ParsedOffer? = extractAndNormalize(rawTexts)

    /**
     * ETAPA 1: Extracción y normalización de distancias (m y km), tarifa y parada intermedia.
     */
    fun extractAndNormalize(rawTexts: List<String>): ParsedOffer? {
        if (rawTexts.isEmpty()) return null

        val distancesMeters = mutableListOf<Int>()
        var detectedFare: Double? = null

        for (raw in rawTexts) {
            val text = raw.trim()
            if (text.isEmpty()) continue

            val distMatches = distanceRegex.findAll(text).toList()
            if (distMatches.isNotEmpty()) {
                for (match in distMatches) {
                    val value = parseLocalizedNumber(match.groupValues[1]) ?: continue
                    val unit = match.groupValues[2].lowercase()
                    val meters = if (unit.startsWith("k")) {
                        (value * 1000.0).roundToInt()
                    } else {
                        value.roundToInt()
                    }
                    if (meters in 1..200_000) {
                        distancesMeters.add(meters)
                    }
                }
            }

            if (detectedFare == null) {
                val currencyMatch = currencyFareRegex.find(text)
                if (currencyMatch != null) {
                    val parsed = parseLocalizedNumber(currencyMatch.groupValues[1])
                    if (parsed != null && parsed >= 1.0) {
                        detectedFare = parsed
                    }
                }
            }
        }

        if (detectedFare == null) {
            for (raw in rawTexts) {
                val text = raw.trim()
                if (text.isEmpty() || distanceRegex.containsMatchIn(text) || timePattern.containsMatchIn(text)) {
                    continue
                }
                val plainMatch = plainNumberRegex.matchEntire(text)
                if (plainMatch != null) {
                    val parsed = parseLocalizedNumber(plainMatch.groupValues[1])
                    if (parsed != null && parsed >= 100.0) {
                        detectedFare = parsed
                        break
                    }
                }
            }
        }

        val fare = detectedFare ?: return null
        if (distancesMeters.isEmpty()) return null

        // Primera distancia = recogida (pickup), segunda = trayecto (trip).
        // Si solo hay 1 distancia visible: recogida = 0 m y trayecto = distancia única.
        val pickupMeters = if (distancesMeters.size >= 2) distancesMeters[0] else 0
        val tripMeters = if (distancesMeters.size >= 2) distancesMeters[1] else distancesMeters[0]
        if (tripMeters <= 0) return null

        val totalMeters = pickupMeters + tripMeters
        if (totalMeters <= 0) return null

        val pickupKm = pickupMeters / 1000.0
        val tripKm = tripMeters / 1000.0
        val totalKm = totalMeters / 1000.0
        val ratePerKm = (fare / totalKm)
        val hasIntermediateStop = detectIntermediateStop(rawTexts)

        return ParsedOffer(
            pickupMeters = pickupMeters,
            tripMeters = tripMeters,
            totalMeters = totalMeters,
            fare = fare,
            ratePerKm = ratePerKm,
            pickupKm = pickupKm,
            tripKm = tripKm,
            totalKm = totalKm,
            hasIntermediateStop = hasIntermediateStop,
        )
    }

    /**
     * Detecta si los textos visibles indican una parada intermedia entre A y B.
     */
    fun detectIntermediateStop(rawTexts: List<String>): Boolean {
        return rawTexts.any { raw ->
            val trimmed = raw.trim()
            trimmed.isNotEmpty() && intermediateStopRegex.containsMatchIn(trimmed)
        }
    }

    /**
     * ETAPA 2: Filtros iniciales obligatorios antes de evaluar rentabilidad/decisión.
     * Retorna el motivo de rechazo si debe omitirse (SKIP), o null si supera los filtros.
     */
    fun applyInitialFilters(offer: ParsedOffer, settings: BotSettings): String? {
        if (settings.maxPickupMeters < 0 ||
            !settings.ratePer1000m.isFinite() ||
            settings.ratePer1000m <= 0.0 ||
            !offer.fare.isFinite() ||
            offer.tripMeters <= 0
        ) {
            return "Parámetros inválidos"
        }

        if (offer.pickupMeters > settings.maxPickupMeters) {
            return "Recogida ${offer.pickupMeters}m > máx ${settings.maxPickupMeters}m"
        }

        if (offer.hasIntermediateStop && settings.rejectIntermediateStops) {
            return "Parada intermedia detectada (A→B)"
        }

        return null
    }

    /**
     * ETAPA 3: Cálculo de rentabilidad por metros/km (sin tope máximo, con piso opcional y multiplicador de parada).
     */
    fun calculateProfitability(offer: ParsedOffer, settings: BotSettings): ProfitabilityMetrics {
        val totalMeters = offer.pickupMeters + offer.tripMeters
        val totalKm = totalMeters / 1000.0
        val baseRequired = totalKm * settings.ratePer1000m
        val stopMultiplier = if (offer.hasIntermediateStop &&
            !settings.rejectIntermediateStops &&
            settings.intermediateStopMultiplier.isFinite() &&
            settings.intermediateStopMultiplier > 1.0
        ) {
            settings.intermediateStopMultiplier
        } else {
            1.0
        }
        val adjustedRequired = baseRequired * stopMultiplier
        val minRequired = if (settings.serviceFloorFare.isFinite() && settings.serviceFloorFare > 0.0) {
            max(settings.serviceFloorFare, adjustedRequired)
        } else {
            adjustedRequired
        }
        val ratePerKm = if (totalKm > 0.0) offer.fare / totalKm else 0.0
        return ProfitabilityMetrics(
            totalMeters = totalMeters,
            totalKm = totalKm,
            minRequired = minRequired,
            ratePerKm = ratePerKm,
        )
    }

    /**
     * ETAPA 4: Decisión única (ACCEPT, COUNTER_OFFER o SKIP).
     */
    fun decideAction(
        offer: ParsedOffer,
        profitability: ProfitabilityMetrics,
        settings: BotSettings,
    ): OfferEvaluation {
        val minRequired = profitability.minRequired
        val normalizedOffer = offer.copy(
            totalMeters = profitability.totalMeters,
            pickupKm = offer.pickupMeters / 1000.0,
            tripKm = offer.tripMeters / 1000.0,
            totalKm = profitability.totalKm,
            ratePerKm = profitability.ratePerKm,
        )

        if (normalizedOffer.fare >= minRequired) {
            return OfferEvaluation(
                offer = normalizedOffer,
                matches = true,
                reason = "ACCEPT • ${profitability.totalMeters}m (${String.format(Locale.US, "%.1f", profitability.totalKm)}km), $${normalizedOffer.fare.roundToInt()} >= $${minRequired.roundToInt()}",
                action = OfferAction.ACCEPT,
                requiredFare = minRequired,
                counterOfferAmount = null
            )
        }

        val marginPct = settings.counterOfferMaxMarginPercent.coerceIn(0, 95)
        if (settings.counterOfferEnabled && marginPct > 0 && minRequired > 0.0) {
            val maxDiffAllowed = (minRequired * (marginPct / 100.0)) + 1e-6
            if ((minRequired - normalizedOffer.fare) <= maxDiffAllowed) {
                val targetCounter = roundUpToHundred(minRequired)
                return OfferEvaluation(
                    offer = normalizedOffer,
                    matches = false,
                    reason = "COUNTER $$targetCounter (ofrecida $${normalizedOffer.fare.roundToInt()} < min $${minRequired.roundToInt()})",
                    action = OfferAction.COUNTER_OFFER,
                    requiredFare = minRequired,
                    counterOfferAmount = targetCounter
                )
            }
        }

        return OfferEvaluation(
            offer = normalizedOffer,
            matches = false,
            reason = "SKIP • $${normalizedOffer.fare.roundToInt()} < min $${minRequired.roundToInt()} (${profitability.totalMeters}m)",
            action = OfferAction.REJECT,
            requiredFare = minRequired,
            counterOfferAmount = null
        )
    }

    /**
     * Ejecuta en secuencia las Etapas 2 -> 3 -> 4 sobre una oferta ya normalizada (Etapa 1).
     */
    fun evaluate(offer: ParsedOffer, settings: BotSettings): OfferEvaluation {
        val totalMeters = offer.pickupMeters + offer.tripMeters
        val totalKm = totalMeters / 1000.0
        val normalizedOffer = offer.copy(
            totalMeters = totalMeters,
            pickupKm = offer.pickupMeters / 1000.0,
            tripKm = offer.tripMeters / 1000.0,
            totalKm = totalKm,
            ratePerKm = if (totalKm > 0.0) offer.fare / totalKm else 0.0,
        )

        val filterRejection = applyInitialFilters(normalizedOffer, settings)
        val profitability = if (settings.ratePer1000m.isFinite() && settings.ratePer1000m > 0.0) {
            calculateProfitability(normalizedOffer, settings)
        } else {
            ProfitabilityMetrics(totalMeters = totalMeters, totalKm = totalKm, minRequired = 0.0, ratePerKm = normalizedOffer.ratePerKm)
        }

        if (filterRejection != null) {
            return OfferEvaluation(
                offer = normalizedOffer,
                matches = false,
                reason = filterRejection,
                action = OfferAction.REJECT,
                requiredFare = profitability.minRequired,
                counterOfferAmount = null
            )
        }

        return decideAction(normalizedOffer, profitability, settings)
    }

    /**
     * Formato de depuración en vivo:
     * {totalMeters}m ({totalKm}km) | Min:{minRequired} | Of:{offer} | {action}
     */
    fun formatDebugSummary(offer: ParsedOffer, evaluation: OfferEvaluation): String {
        val totalMeters = offer.pickupMeters + offer.tripMeters
        val totalKmStr = String.format(Locale.US, "%.1f", totalMeters / 1000.0)
        return "${totalMeters}m (${totalKmStr}km) | Min:${evaluation.requiredFare.roundToInt()} | Of:${offer.fare.roundToInt()} | ${evaluation.decisionLabel}"
    }

    /**
     * Redondea hacia arriba al múltiplo de 100 más cercano evitando desbordes por precisión flotante.
     */
    fun roundUpToHundred(value: Double): Int {
        if (!value.isFinite() || value <= 0.0) return 0
        val safeValue = max(0.0, value - 1e-6)
        return (ceil(safeValue / 100.0) * 100.0).toInt()
    }

    /**
     * Escanea el árbol de accesibilidad y preserva tarjetas completas aunque su subárbol
     * tenga un contenedor interno con solo el trayecto y la tarifa.
     */
    fun extractCardsFromSnapshot(
        root: OfferNodeSnapshot,
        settings: BotSettings,
    ): List<ScannedOfferCard> {
        val childCards = mutableListOf<ScannedOfferCard>()
        for (child in root.children) {
            childCards.addAll(extractCardsFromSnapshot(child, settings))
        }

        val subtreeTexts = mutableListOf<String>()
        collectSnapshotTexts(root, subtreeTexts)
        val parentOffer = extractAndNormalize(subtreeTexts)

        if (childCards.size >= 2) {
            val splitSingleCard = childCards.size == 2 &&
                childCards.all { it.offer.pickupMeters == 0 && it.offer.fare == childCards[0].offer.fare } &&
                parentOffer != null &&
                parentOffer.pickupMeters > 0
            if (splitSingleCard) {
                val evaluation = evaluate(parentOffer!!, settings)
                return listOf(ScannedOfferCard(nodeId = root.nodeId, offer = parentOffer, evaluation = evaluation))
            }
            return childCards
        }

        if (childCards.size == 1) {
            val singleChild = childCards[0]
            if (parentOffer != null &&
                ((singleChild.offer.pickupMeters == 0 && parentOffer.pickupMeters > 0) ||
                    (parentOffer.hasIntermediateStop && !singleChild.offer.hasIntermediateStop))
            ) {
                val evaluation = evaluate(parentOffer, settings)
                return listOf(ScannedOfferCard(nodeId = root.nodeId, offer = parentOffer, evaluation = evaluation))
            }
            return childCards
        }

        val offer = parentOffer ?: return emptyList()
        val evaluation = evaluate(offer, settings)
        return listOf(ScannedOfferCard(nodeId = root.nodeId, offer = offer, evaluation = evaluation))
    }

    /**
     * Extrae únicamente la tarifa visible en una lista de textos (para validación cruzada en detalle).
     */
    fun extractFareFromTexts(rawTexts: List<String>): Double? {
        for (raw in rawTexts) {
            val text = raw.trim()
            if (text.isEmpty()) continue
            val currencyMatch = currencyFareRegex.find(text)
            if (currencyMatch != null) {
                val parsed = parseLocalizedNumber(currencyMatch.groupValues[1])
                if (parsed != null && parsed >= 1.0) return parsed
            }
        }
        for (raw in rawTexts) {
            val text = raw.trim()
            if (text.isEmpty() || distanceRegex.containsMatchIn(text) || timePattern.containsMatchIn(text)) continue
            val plainMatch = plainNumberRegex.matchEntire(text)
            if (plainMatch != null) {
                val parsed = parseLocalizedNumber(plainMatch.groupValues[1])
                if (parsed != null && parsed >= 100.0) return parsed
            }
        }
        return null
    }

    /**
     * Selecciona la mejor tarjeta visible para aceptación directa (mayor $/km).
     */
    fun selectBestCard(cards: List<ScannedOfferCard>): ScannedOfferCard? {
        return cards.asSequence()
            .filter { it.evaluation.action == OfferAction.ACCEPT }
            .maxByOrNull { it.offer.ratePerKm }
    }

    /**
     * Selecciona la mejor tarjeta candidata a contraoferta cuando ninguna cumple aceptación directa.
     */
    fun selectBestCounterOfferCard(cards: List<ScannedOfferCard>): ScannedOfferCard? {
        return cards.asSequence()
            .filter { it.evaluation.action == OfferAction.COUNTER_OFFER && it.evaluation.counterOfferAmount != null }
            .maxByOrNull { it.offer.ratePerKm }
    }

    private fun collectSnapshotTexts(node: OfferNodeSnapshot, out: MutableList<String>) {
        out.addAll(node.texts)
        for (child in node.children) {
            collectSnapshotTexts(child, out)
        }
    }

    internal fun parseLocalizedNumber(rawNumber: String): Double? {
        val cleaned = rawNumber.trim().replace(" ", "")
        if (cleaned.isEmpty()) return null

        val hasDot = cleaned.contains('.')
        val hasComma = cleaned.contains(',')

        val normalized = when {
            hasDot && hasComma -> {
                val lastDot = cleaned.lastIndexOf('.')
                val lastComma = cleaned.lastIndexOf(',')
                if (lastComma > lastDot) {
                    cleaned.replace(".", "").replace(",", ".")
                } else {
                    cleaned.replace(",", "")
                }
            }
            hasDot -> {
                val parts = cleaned.split('.')
                if (parts.size > 1 && parts.last().length == 3 && parts.drop(1).all { it.length == 3 }) {
                    cleaned.replace(".", "")
                } else {
                    cleaned
                }
            }
            hasComma -> {
                val parts = cleaned.split(',')
                if (parts.size > 1 && parts.last().length == 3 && parts.drop(1).all { it.length == 3 }) {
                    cleaned.replace(",", "")
                } else {
                    cleaned.replace(",", ".")
                }
            }
            else -> cleaned
        }

        return normalized.toDoubleOrNull()?.takeIf { it.isFinite() }
    }
}
