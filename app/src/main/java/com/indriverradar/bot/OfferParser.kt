package com.indriverradar.bot

import kotlin.math.roundToInt

/**
 * Oferta de viaje extraída desde una tarjeta o pantalla de oferta.
 * Todas las distancias se convierten a metros enteros para evitar errores decimales:
 * - metros_totales = pickupMeters + tripMeters
 * - valor_por_km = (fare / totalMeters) * 1000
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
 * Resultado de evaluar una oferta frente a los parámetros configurados en [BotSettings].
 */
data class OfferEvaluation(
    val offer: ParsedOffer,
    val matches: Boolean,
    val reason: String,
)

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
 * Analizador puro de textos extraídos del árbol AccessibilityNodeInfo.
 * Realiza toda la aritmética de distancia en metros enteros:
 * - Distancias en km se multiplican por 1000 -> metros.
 * - metros_totales = metros_recogida + metros_trayecto
 * - valor_por_km = (tarifa / metros_totales) * 1000
 */
object OfferParser {

    // Captura distancias con unidad m o km (ej. "450 m", "1.2 km", "1,2 km")
    private val distanceRegex = Regex(
        """(\d+(?:[.,]\d+)?)\s*(km|m)\b""",
        RegexOption.IGNORE_CASE
    )

    // Captura tarifas precedidas de símbolo/moneda o números enteros/decimales relevantes
    private val currencyFareRegex = Regex(
        """(?:COP|USD|MXN|PEN|ARS|CLP|S/|\$|€)\s*([\d.,]+)""",
        RegexOption.IGNORE_CASE
    )

    // Número suelto cuando no incluye prefijo de moneda (ej. "7500" o "7.500")
    private val plainNumberRegex = Regex("""^\s*([\d.,]+)\s*$""")

    // Descarta horas ("14:35") o calificaciones ("4.9")
    private val timePattern = Regex("""\d{1,2}:\d{2}""")

    fun parseFromTexts(rawTexts: List<String>): ParsedOffer? {
        if (rawTexts.isEmpty()) return null

        val distancesMeters = mutableListOf<Int>()
        var detectedFare: Double? = null

        for (raw in rawTexts) {
            val text = raw.trim()
            if (text.isEmpty()) continue

            // 1. Buscar todas las distancias presentes en el texto del nodo y convertir todo a metros
            val distMatches = distanceRegex.findAll(text).toList()
            if (distMatches.isNotEmpty()) {
                for (match in distMatches) {
                    val value = parseLocalizedNumber(match.groupValues[1]) ?: continue
                    val unit = match.groupValues[2].lowercase()
                    val meters = if (unit == "km") (value * 1000.0).roundToInt() else value.roundToInt()
                    if (meters in 1..200_000) {
                        distancesMeters.add(meters)
                    }
                }
            }

            // 2. Buscar tarifa con prefijo de moneda ($7.500, COP 7.500, etc.)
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

        // 3. Respaldo: si no hubo prefijo de moneda, buscar un número suelto (ej. "7500" o "7.500")
        if (detectedFare == null) {
            for (raw in rawTexts) {
                val text = raw.trim()
                if (text.isEmpty() || distanceRegex.containsMatchIn(text) || timePattern.containsMatchIn(text)) {
                    continue
                }
                val plainMatch = plainNumberRegex.matchEntire(text)
                if (plainMatch != null) {
                    val parsed = parseLocalizedNumber(plainMatch.groupValues[1])
                    // Evitar confundir calificaciones (<= 5.0) cuando es número suelto sin símbolo
                    if (parsed != null && parsed >= 100.0) {
                        detectedFare = parsed
                        break
                    }
                }
            }
        }

        val fare = detectedFare ?: return null
        if (distancesMeters.isEmpty()) return null

        // Si hay 2+ distancias en la tarjeta: la primera es recogida y la segunda el trayecto.
        // Si solo hay 1 distancia visible, recogida = 0 m y trayecto = distancia única.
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

    fun evaluate(offer: ParsedOffer, settings: BotSettings): OfferEvaluation {
        if (settings.maxPickupMeters < 0 ||
            settings.minTripMeters <= 0 ||
            settings.maxTripMeters < settings.minTripMeters ||
            !settings.minRatePerKm.isFinite() ||
            !settings.maxRatePerKm.isFinite() ||
            (settings.maxRatePerKm > 0.0 && settings.maxRatePerKm < settings.minRatePerKm)
        ) {
            return OfferEvaluation(
                offer = offer,
                matches = false,
                reason = "Rangos de filtro inválidos"
            )
        }
        if (offer.pickupMeters > settings.maxPickupMeters) {
            return OfferEvaluation(
                offer = offer,
                matches = false,
                reason = "Recogida ${offer.pickupMeters}m > máx ${settings.maxPickupMeters}m"
            )
        }
        if (offer.tripMeters < settings.minTripMeters || offer.tripMeters > settings.maxTripMeters) {
            return OfferEvaluation(
                offer = offer,
                matches = false,
                reason = "Trayecto ${offer.tripMeters}m fuera de [${settings.minTripMeters}..${settings.maxTripMeters}]m"
            )
        }
        if (offer.ratePerKm < settings.minRatePerKm) {
            return OfferEvaluation(
                offer = offer,
                matches = false,
                reason = "Valor/km $${offer.ratePerKm.roundToInt()} < mín $${settings.minRatePerKm.roundToInt()}"
            )
        }
        if (settings.maxRatePerKm > 0.0 && offer.ratePerKm > settings.maxRatePerKm) {
            return OfferEvaluation(
                offer = offer,
                matches = false,
                reason = "Valor/km $${offer.ratePerKm.roundToInt()} > máx $${settings.maxRatePerKm.roundToInt()}"
            )
        }
        return OfferEvaluation(
            offer = offer,
            matches = true,
            reason = "Válida • ${offer.pickupMeters}m+${offer.tripMeters}m=${offer.totalMeters}m, $${offer.ratePerKm.roundToInt()}/km"
        )
    }

    /**
     * Escanea un árbol de nodos y extrae cada tarjeta individual visible en la sábana.
     * Evita confundir contenedores padres (como RecyclerView) con una sola tarjeta combinada:
     * si algún hijo ya produce tarjetas válidas, se devuelven exclusivamente las tarjetas hijas.
     */
    fun extractCardsFromSnapshot(
        root: OfferNodeSnapshot,
        settings: BotSettings,
    ): List<ScannedOfferCard> {
        val childCards = mutableListOf<ScannedOfferCard>()
        for (child in root.children) {
            childCards.addAll(extractCardsFromSnapshot(child, settings))
        }
        if (childCards.isNotEmpty()) {
            return childCards
        }

        val subtreeTexts = mutableListOf<String>()
        collectSnapshotTexts(root, subtreeTexts)
        val offer = parseFromTexts(subtreeTexts) ?: return emptyList()
        val evaluation = evaluate(offer, settings)
        return listOf(ScannedOfferCard(nodeId = root.nodeId, offer = offer, evaluation = evaluation))
    }

    /**
     * Selecciona la mejor tarjeta visible que cumpla los filtros (mayor $/km).
     */
    fun selectBestCard(cards: List<ScannedOfferCard>): ScannedOfferCard? {
        return cards.asSequence()
            .filter { it.evaluation.matches }
            .maxByOrNull { it.offer.ratePerKm }
    }

    private fun collectSnapshotTexts(node: OfferNodeSnapshot, out: MutableList<String>) {
        out.addAll(node.texts)
        for (child in node.children) {
            collectSnapshotTexts(child, out)
        }
    }

    /**
     * Convierte números con formato local:
     * - "7.500" o "7,500" -> 7500.0 (separador de miles de 3 dígitos)
     * - "1.2" o "1,2" -> 1.2 (decimal)
     * - "12.500,75" o "12,500.75" -> 12500.75
     */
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
                    // Formato 12.500,50
                    cleaned.replace(".", "").replace(",", ".")
                } else {
                    // Formato 12,500.50
                    cleaned.replace(",", "")
                }
            }
            hasDot -> {
                val parts = cleaned.split('.')
                // Si la última parte tiene exactamente 3 dígitos (ej. 7.500 o 1.200.000), es separador de miles
                if (parts.size > 1 && parts.last().length == 3 && parts.drop(1).all { it.length == 3 }) {
                    cleaned.replace(".", "")
                } else {
                    cleaned
                }
            }
            hasComma -> {
                val parts = cleaned.split(',')
                // "7,500" -> 7500, mientras "1,2" -> 1.2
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
