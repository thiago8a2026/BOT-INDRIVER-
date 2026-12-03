package com.indriverradar.bot

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Oferta de viaje extraída desde una tarjeta o pantalla de oferta.
 * Todas las distancias se convierten a metros enteros:
 * - totalMeters = pickupMeters + tripMeters
 * - ratePerKm = (fare / totalMeters) * 1000
 */
data class ParsedOffer(
    val pickupMeters: Int,
    val tripMeters: Int,
    val totalMeters: Int,
    val fare: Double,
    val ratePerKm: Double,
) {
    /** Firma determinística para evitar repetir la misma tarjeta consecutiva. */
    val signature: String
        get() = "${pickupMeters}_${tripMeters}_${fare.roundToInt()}"
}

/**
 * Decisión final tras evaluar una solicitud puramente en metros.
 */
enum class OfferAction(val auditLabel: String) {
    ACCEPT("ACCEPT"),
    COUNTER_OFFER("COUNTER"),
    REJECT("SKIP")
}

/**
 * Resultado de evaluar una oferta frente a [BotSettings.ratePer1000m] sobre distancia total en metros.
 */
data class OfferEvaluation(
    val offer: ParsedOffer,
    val matches: Boolean,
    val reason: String,
    val action: OfferAction = if (matches) OfferAction.ACCEPT else OfferAction.REJECT,
    val requiredFare: Double = 0.0,
    val counterOfferAmount: Int? = null,
) {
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
 * Evaluador reconstruido de solicitudes de inDriver:
 * 1. pickupMeters <= maxPickupMeters
 * 2. totalMeters = pickupMeters + tripMeters
 * 3. requiredFare = (totalMeters / 1000.0) * ratePer1000m (sin piso fijo ni tope máximo)
 * 4. offer >= requiredFare -> ACCEPT; dentro del margen de contraoferta -> COUNTER (redondeado a 100); si no -> SKIP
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

    fun parseFromTexts(rawTexts: List<String>): ParsedOffer? {
        if (rawTexts.isEmpty()) return null

        val distancesMeters = mutableListOf<Int>()
        var detectedFare: Double? = null

        for (raw in rawTexts) {
            val text = raw.trim()
            if (text.isEmpty()) continue

            // 1. Extraer distancias y convertir todas a metros enteros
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

            // 2. Buscar tarifa con prefijo de moneda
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

        // 3. Respaldo: número suelto >= 100 cuando no incluye símbolo de moneda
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

        val ratePerKm = (fare / totalMeters.toDouble()) * 1000.0

        return ParsedOffer(
            pickupMeters = pickupMeters,
            tripMeters = tripMeters,
            totalMeters = totalMeters,
            fare = fare,
            ratePerKm = ratePerKm,
        )
    }

    /**
     * Evalúa una solicitud puramente por metros sin piso fijo de servicio ni tope máximo:
     * requiredFare = (totalMeters / 1000.0) * ratePer1000m
     */
    fun evaluate(offer: ParsedOffer, settings: BotSettings): OfferEvaluation {
        if (settings.maxPickupMeters < 0 ||
            !settings.ratePer1000m.isFinite() ||
            settings.ratePer1000m <= 0.0
        ) {
            return OfferEvaluation(
                offer = offer,
                matches = false,
                reason = "Parámetros inválidos",
                action = OfferAction.REJECT
            )
        }

        if (offer.pickupMeters > settings.maxPickupMeters) {
            return OfferEvaluation(
                offer = offer,
                matches = false,
                reason = "Recogida ${offer.pickupMeters}m > máx ${settings.maxPickupMeters}m",
                action = OfferAction.REJECT
            )
        }

        val totalMeters = offer.pickupMeters + offer.tripMeters
        val requiredFare = (totalMeters / 1000.0) * settings.ratePer1000m

        if (offer.fare >= requiredFare) {
            return OfferEvaluation(
                offer = offer,
                matches = true,
                reason = "ACCEPT • ${offer.pickupMeters}m+${offer.tripMeters}m=${totalMeters}m, $${offer.fare.roundToInt()} >= $${requiredFare.roundToInt()}",
                action = OfferAction.ACCEPT,
                requiredFare = requiredFare,
                counterOfferAmount = null
            )
        }

        val marginPct = settings.counterOfferMaxMarginPercent.coerceIn(0, 95)
        if (settings.counterOfferEnabled && marginPct > 0 && requiredFare > 0.0) {
            val maxDiffAllowed = (requiredFare * (marginPct / 100.0)) + 1e-6
            if ((requiredFare - offer.fare) <= maxDiffAllowed) {
                val targetCounter = roundUpToHundred(requiredFare)
                return OfferEvaluation(
                    offer = offer,
                    matches = false,
                    reason = "COUNTER $$targetCounter (ofrecida $${offer.fare.roundToInt()} < req $${requiredFare.roundToInt()})",
                    action = OfferAction.COUNTER_OFFER,
                    requiredFare = requiredFare,
                    counterOfferAmount = targetCounter
                )
            }
        }

        return OfferEvaluation(
            offer = offer,
            matches = false,
            reason = "SKIP • $${offer.fare.roundToInt()} < req $${requiredFare.roundToInt()} (${totalMeters}m)",
            action = OfferAction.REJECT,
            requiredFare = requiredFare
        )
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
        val parentOffer = parseFromTexts(subtreeTexts)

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
                singleChild.offer.pickupMeters == 0 &&
                parentOffer.pickupMeters > 0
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
