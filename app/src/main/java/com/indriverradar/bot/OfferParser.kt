package com.indriverradar.bot

import kotlin.math.roundToInt

/**
 * Oferta de viaje extraída desde los nodos visibles en pantalla.
 */
data class ParsedOffer(
    val pickupMeters: Int,
    val tripMeters: Int,
    val fare: Double,
    val ratePerKm: Double,
) {
    /** Firma determinística para evitar aceptar dos veces la misma tarjeta consecutiva. */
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
 * Analizador puro de textos extraídos del árbol AccessibilityNodeInfo.
 * Soporta formatos comunes en inDriver:
 * - Distancias: "450 m", "450m", "1.2 km", "1,2 km", "15 km"
 * - Tarifas: "$7.500", "COP 7.500", "COP 7,500", "7500", "$12.50"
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

            // 1. Buscar todas las distancias presentes en el texto del nodo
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

        // Si hay 2+ distancias en la tarjeta: la primera suele ser recogida y la segunda el viaje.
        // Si solo hay 1 distancia visible, se asume como distancia del trayecto (recogida = 0 m).
        val pickupMeters = if (distancesMeters.size >= 2) distancesMeters[0] else 0
        val tripMeters = if (distancesMeters.size >= 2) distancesMeters[1] else distancesMeters[0]
        if (tripMeters <= 0) return null

        val tripKm = tripMeters / 1000.0
        val ratePerKm = fare / tripKm

        return ParsedOffer(
            pickupMeters = pickupMeters,
            tripMeters = tripMeters,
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
            settings.maxRatePerKm < settings.minRatePerKm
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
        if (offer.ratePerKm < settings.minRatePerKm || offer.ratePerKm > settings.maxRatePerKm) {
            return OfferEvaluation(
                offer = offer,
                matches = false,
                reason = "Tarifa/km ${offer.ratePerKm.roundToInt()} fuera de [${settings.minRatePerKm.roundToInt()}..${settings.maxRatePerKm.roundToInt()}]"
            )
        }
        return OfferEvaluation(
            offer = offer,
            matches = true,
            reason = "Aceptada • ${offer.pickupMeters}m recogida, ${offer.tripMeters}m viaje, $${offer.ratePerKm.roundToInt()}/km"
        )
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
