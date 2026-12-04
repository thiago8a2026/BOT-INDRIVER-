package com.indriverradar.bot

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Etapa 1: Oferta extraída y normalizada en KILÓMETROS decimales (y su equivalente en metros).
 * - Si solo hay 1 distancia visible (sábana "Solicitudes de viaje"): `isPickupOnlyPreview = true`,
 *   donde esa distancia es `pickupKm` y `tripKm = 0.0`.
 * - En tarjeta abierta (2+ distancias): `totalKm = pickupKm + tripKm`.
 */
data class ParsedOffer(
    val pickupKm: Double,
    val tripKm: Double,
    val totalKm: Double = pickupKm + tripKm,
    val pickupMeters: Int = (pickupKm * 1000.0).roundToInt(),
    val tripMeters: Int = (tripKm * 1000.0).roundToInt(),
    val totalMeters: Int = pickupMeters + tripMeters,
    val fare: Double,
    val ratePerKm: Double,
    val hasIntermediateStop: Boolean = false,
    val isPickupOnlyPreview: Boolean = false,
) {
    /** Firma determinística para evitar repetir la misma tarjeta consecutiva. */
    val signature: String
        get() = "${pickupMeters}_${tripMeters}_${fare.roundToInt()}_${if (hasIntermediateStop) 1 else 0}_${if (isPickupOnlyPreview) 1 else 0}"
}

/**
 * Etapa 3: Resultado de rentabilidad calculada por kilómetros.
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
    OPEN_PREVIEW("OPEN"),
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
    val auditCode: String = action.auditLabel,
    val configuredRatePerKm: Double = 0.0,
) {
    val minRequired: Double
        get() = requiredFare

    val decisionLabel: String
        get() = auditCode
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
 * Tarjeta válida detectada en la sábana junto con su evaluación y huella temporal.
 */
data class ScannedOfferCard(
    val nodeId: Int,
    val offer: ParsedOffer,
    val evaluation: OfferEvaluation,
    val cardKey: String = "",
)

/**
 * Evaluador unificado en KILÓMETROS para inDriver:
 * 1. EXTRACCIÓN Y NORMALIZACIÓN: `520 metro` -> `0.52 km`, `~1,7 km` -> `1.7 km`, `11,2 km` -> `11.2 km`.
 * 2. FILTROS INICIALES: `pickupKm <= maxPickupKm` y política de parada intermedia.
 * 3. RENTABILIDAD SOLO TRAYECTO A -> B (`tripKm`, SIN sumar recogida):
 *    - Lista general (solo recogida visible): filtra por `pickupKm <= maxPickupKm` antes de abrir (`OPEN`).
 *    - Tarjeta abierta (`tripKm` visible): `minRequired = tripKm * ratePer1Km` (con multiplicador de parada/piso si aplican).
 * 4. DECISIÓN: ACCEPT (`offer >= minRequired`), COUNTER (lápiz redondeado a 100) o SKIP.
 */
object OfferParser {

    // Captura distancias en m/km limpiando "~" y espacios (ej. "~3,6 km", "10.2 km", "500 m", "~0 metro")
    private val distanceRegex = Regex(
        """~?\s*(\d+(?:[.,]\d+)?)\s*(kms?|mts?|metros?|meters?|m)\b""",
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
     * ETAPA 1: Extracción y normalización de distancias a KILÓMETROS decimales (y metros),
     * tarifa ofrecida y detección de parada intermedia.
     */
    fun extractAndNormalize(rawTexts: List<String>): ParsedOffer? {
        if (rawTexts.isEmpty()) return null

        val distancesKm = mutableListOf<Double>()
        var detectedFare: Double? = null

        for (raw in rawTexts) {
            val text = raw.trim()
            if (text.isEmpty()) continue

            val distMatches = distanceRegex.findAll(text).toList()
            if (distMatches.isNotEmpty()) {
                for (match in distMatches) {
                    val value = parseLocalizedNumber(match.groupValues[1]) ?: continue
                    val unit = match.groupValues[2].lowercase()
                    val km = if (unit.startsWith("k")) value else value / 1000.0
                    if (km.isFinite() && km >= 0.0 && km <= 200.0) {
                        distancesKm.add(km)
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
        if (distancesKm.isEmpty()) return null

        // Lista general ("Solicitudes de viaje"): 1 sola distancia visible = distancia de recogida (pickupKm).
        // Solicitud abierta / tarjeta completa: 1ª distancia = recogida (pickupKm), 2ª = trayecto (tripKm).
        val isPickupOnly = distancesKm.size == 1
        val pickupKm = distancesKm[0]
        val tripKm = if (distancesKm.size >= 2) distancesKm[1] else 0.0
        val totalKm = pickupKm + tripKm
        if (!pickupKm.isFinite() || pickupKm < 0.0 || !tripKm.isFinite() || tripKm < 0.0) return null

        val pickupMeters = (pickupKm * 1000.0).roundToInt()
        val tripMeters = (tripKm * 1000.0).roundToInt()
        val totalMeters = pickupMeters + tripMeters
        val ratePerKm = if (!isPickupOnly && tripKm > 0.0) {
            fare / tripKm
        } else if (pickupKm > 0.0) {
            fare / pickupKm
        } else {
            0.0
        }
        val hasIntermediateStop = detectIntermediateStop(rawTexts)

        return ParsedOffer(
            pickupKm = pickupKm,
            tripKm = tripKm,
            totalKm = totalKm,
            pickupMeters = pickupMeters,
            tripMeters = tripMeters,
            totalMeters = totalMeters,
            fare = fare,
            ratePerKm = ratePerKm,
            hasIntermediateStop = hasIntermediateStop,
            isPickupOnlyPreview = isPickupOnly,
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
     * ETAPA 2: Filtros iniciales en kilómetros antes de abrir tarjeta o evaluar rentabilidad.
     */
    fun applyInitialFilters(offer: ParsedOffer, settings: BotSettings): String? {
        return evaluateInitialRejection(offer, settings)?.second
    }

    private fun evaluateInitialRejection(offer: ParsedOffer, settings: BotSettings): Pair<String, String>? {
        if (!settings.ratePer1Km.isFinite() || settings.ratePer1Km <= 0.0) {
            return "SIN_TARIFA_KM" to "Sin tarifa por km válida (> 0)"
        }

        if (!settings.maxPickupKm.isFinite() ||
            settings.maxPickupKm < 0.0 ||
            !offer.fare.isFinite()
        ) {
            return "SKIP" to "Parámetros inválidos"
        }

        if (offer.pickupKm > settings.maxPickupKm + 1e-6) {
            return "SKIP_PICKUP" to "Recogida ${formatKm(offer.pickupKm)}km > máx ${formatKm(settings.maxPickupKm)}km"
        }

        if (offer.hasIntermediateStop && settings.rejectIntermediateStops) {
            return "SKIP_STOP" to "Parada intermedia detectada (A→B)"
        }

        if (!offer.isPickupOnlyPreview && offer.tripKm <= 0.0) {
            return "SIN_AB" to "Sin distancia A->B"
        }

        return null
    }

    /**
     * ETAPA 3: Cálculo de rentabilidad usando ÚNICAMENTE la distancia A -> B (`tripKm`, sin sumar recogida).
     */
    fun calculateProfitability(offer: ParsedOffer, settings: BotSettings): ProfitabilityMetrics {
        if (offer.isPickupOnlyPreview) {
            val pickupKm = offer.pickupKm
            val pickupMeters = (pickupKm * 1000.0).roundToInt()
            val ratePerKm = if (pickupKm > 0.0) offer.fare / pickupKm else 0.0
            return ProfitabilityMetrics(
                totalMeters = pickupMeters,
                totalKm = pickupKm,
                minRequired = 0.0,
                ratePerKm = ratePerKm,
            )
        }

        val tripKm = offer.tripKm
        val tripMeters = (tripKm * 1000.0).roundToInt()
        val minRequired = calculateRequiredFare(
            tripKm = tripKm,
            hasIntermediateStop = offer.hasIntermediateStop,
            settings = settings,
        )
        val ratePerKm = if (tripKm > 0.0) offer.fare / tripKm else 0.0
        return ProfitabilityMetrics(
            totalMeters = tripMeters,
            totalKm = tripKm,
            minRequired = minRequired,
            ratePerKm = ratePerKm,
        )
    }

    fun effectiveStopMultiplier(hasIntermediateStop: Boolean, settings: BotSettings): Double {
        return if (hasIntermediateStop &&
            !settings.rejectIntermediateStops &&
            settings.intermediateStopMultiplier.isFinite() &&
            settings.intermediateStopMultiplier > 1.0
        ) {
            settings.intermediateStopMultiplier
        } else {
            1.0
        }
    }

    fun calculateRequiredFare(
        tripKm: Double,
        hasIntermediateStop: Boolean,
        settings: BotSettings,
    ): Double {
        val baseRequired = tripKm * settings.ratePer1Km
        val adjustedRequired = baseRequired * effectiveStopMultiplier(hasIntermediateStop, settings)
        return if (settings.serviceFloorFare.isFinite() && settings.serviceFloorFare > 0.0) {
            max(settings.serviceFloorFare, adjustedRequired)
        } else {
            adjustedRequired
        }
    }

    /**
     * ETAPA 4: Decisión única (ACCEPT, OPEN_PREVIEW, COUNTER_OFFER o SKIP).
     */
    fun decideAction(
        offer: ParsedOffer,
        profitability: ProfitabilityMetrics,
        settings: BotSettings,
    ): OfferEvaluation {
        if (offer.isPickupOnlyPreview) {
            return OfferEvaluation(
                offer = offer,
                matches = false,
                reason = "OPEN • Recogida ${formatKm(offer.pickupKm)}km <= ${formatKm(settings.maxPickupKm)}km (abrir para leer trayecto)",
                action = OfferAction.OPEN_PREVIEW,
                requiredFare = 0.0,
                counterOfferAmount = null,
                auditCode = "OPEN",
                configuredRatePerKm = settings.ratePer1Km
            )
        }

        val minRequired = profitability.minRequired
        val totalKm = offer.pickupKm + offer.tripKm
        val pickupMeters = (offer.pickupKm * 1000.0).roundToInt()
        val tripMeters = (offer.tripKm * 1000.0).roundToInt()
        val normalizedOffer = offer.copy(
            totalKm = totalKm,
            pickupMeters = pickupMeters,
            tripMeters = tripMeters,
            totalMeters = pickupMeters + tripMeters,
            ratePerKm = profitability.ratePerKm,
        )

        if (normalizedOffer.fare >= minRequired) {
            return OfferEvaluation(
                offer = normalizedOffer,
                matches = true,
                reason = "ACCEPT • A->B ${formatKm(normalizedOffer.tripKm)}km, $${normalizedOffer.fare.roundToInt()} >= $${minRequired.roundToInt()}",
                action = OfferAction.ACCEPT,
                requiredFare = minRequired,
                counterOfferAmount = null,
                auditCode = "ACCEPT",
                configuredRatePerKm = settings.ratePer1Km
            )
        }

        if (settings.counterOfferEnabled && minRequired > 0.0 && normalizedOffer.fare < minRequired) {
            val targetCounter = roundUpToHundred(minRequired)
            return OfferEvaluation(
                offer = normalizedOffer,
                matches = false,
                reason = "COUNTER $$targetCounter (ofrecida $${normalizedOffer.fare.roundToInt()} < min $${minRequired.roundToInt()})",
                action = OfferAction.COUNTER_OFFER,
                requiredFare = minRequired,
                counterOfferAmount = targetCounter,
                auditCode = "COUNTER",
                configuredRatePerKm = settings.ratePer1Km
            )
        }

        return OfferEvaluation(
            offer = normalizedOffer,
            matches = false,
            reason = "SKIP_PRICE • $${normalizedOffer.fare.roundToInt()} < min $${minRequired.roundToInt()} (A->B ${formatKm(normalizedOffer.tripKm)}km)",
            action = OfferAction.REJECT,
            requiredFare = minRequired,
            counterOfferAmount = null,
            auditCode = "SKIP_PRICE",
            configuredRatePerKm = settings.ratePer1Km
        )
    }

    /**
     * Ejecuta en secuencia las Etapas 2 -> 3 -> 4 sobre una oferta normalizada (Etapa 1).
     */
    fun evaluate(offer: ParsedOffer, settings: BotSettings): OfferEvaluation {
        val totalKm = offer.pickupKm + offer.tripKm
        val pickupMeters = (offer.pickupKm * 1000.0).roundToInt()
        val tripMeters = (offer.tripKm * 1000.0).roundToInt()
        val normalizedOffer = offer.copy(
            totalKm = totalKm,
            pickupMeters = pickupMeters,
            tripMeters = tripMeters,
            totalMeters = pickupMeters + tripMeters,
            ratePerKm = if (!offer.isPickupOnlyPreview && offer.tripKm > 0.0) {
                offer.fare / offer.tripKm
            } else if (offer.pickupKm > 0.0) {
                offer.fare / offer.pickupKm
            } else {
                0.0
            },
        )

        val rejection = evaluateInitialRejection(normalizedOffer, settings)
        val profitability = if (settings.ratePer1Km.isFinite() && settings.ratePer1Km > 0.0) {
            calculateProfitability(normalizedOffer, settings)
        } else {
            ProfitabilityMetrics(
                totalMeters = normalizedOffer.tripMeters,
                totalKm = normalizedOffer.tripKm,
                minRequired = 0.0,
                ratePerKm = normalizedOffer.ratePerKm
            )
        }

        if (rejection != null) {
            return OfferEvaluation(
                offer = normalizedOffer,
                matches = false,
                reason = rejection.second,
                action = OfferAction.REJECT,
                requiredFare = if (rejection.first == "SKIP_PICKUP" || rejection.first == "SIN_AB" || rejection.first == "SIN_TARIFA_KM") 0.0 else profitability.minRequired,
                counterOfferAmount = null,
                auditCode = rejection.first,
                configuredRatePerKm = settings.ratePer1Km.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            )
        }

        return decideAction(normalizedOffer, profitability, settings)
    }

    /**
     * Formato de diagnóstico unificado en vivo:
     * `Rec:{pickupKm}km | A->B:{tripKm}km | Rate:{ratePerKm} | Cnt:{usedAmount} | {status}`
     */
    fun formatDebugSummary(offer: ParsedOffer, evaluation: OfferEvaluation): String {
        val tripDisplay = if (offer.isPickupOnlyPreview) 0.0 else offer.tripKm
        val cntDisplay = evaluation.counterOfferAmount ?: 0
        return "Rec:${formatKm(offer.pickupKm)}km | A->B:${formatKm(tripDisplay)}km | Rate:${formatRateDisplay(evaluation.configuredRatePerKm)} | Cnt:$cntDisplay | ${evaluation.decisionLabel}"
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
     * divida recogida y trayecto en contenedores hijos.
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
                childCards.all { it.offer.isPickupOnlyPreview && it.offer.fare == childCards[0].offer.fare } &&
                parentOffer != null &&
                !parentOffer.isPickupOnlyPreview
            if (splitSingleCard) {
                val evaluation = evaluate(parentOffer!!, settings)
                return listOf(
                    ScannedOfferCard(
                        nodeId = root.nodeId,
                        offer = parentOffer,
                        evaluation = evaluation,
                        cardKey = buildCardFingerprint(parentOffer, subtreeTexts)
                    )
                )
            }
            return childCards
        }

        if (childCards.size == 1) {
            val singleChild = childCards[0]
            if (parentOffer != null &&
                ((singleChild.offer.isPickupOnlyPreview && !parentOffer.isPickupOnlyPreview) ||
                    (parentOffer.hasIntermediateStop && !singleChild.offer.hasIntermediateStop))
            ) {
                val evaluation = evaluate(parentOffer, settings)
                return listOf(
                    ScannedOfferCard(
                        nodeId = root.nodeId,
                        offer = parentOffer,
                        evaluation = evaluation,
                        cardKey = buildCardFingerprint(parentOffer, subtreeTexts)
                    )
                )
            }
            return childCards
        }

        val offer = parentOffer ?: return emptyList()
        val evaluation = evaluate(offer, settings)
        return listOf(
            ScannedOfferCard(
                nodeId = root.nodeId,
                offer = offer,
                evaluation = evaluation,
                cardKey = buildCardFingerprint(offer, subtreeTexts)
            )
        )
    }

    /**
     * Genera un identificador temporal estable de la tarjeta (recogida + oferta + texto descriptivo)
     * para evitar reabrir de inmediato solicitudes recién descartadas.
     */
    fun buildCardFingerprint(offer: ParsedOffer, rawTexts: List<String>): String {
        val descriptors = rawTexts.asSequence()
            .map { it.trim() }
            .filter { text ->
                text.isNotEmpty() &&
                    !distanceRegex.containsMatchIn(text) &&
                    !currencyFareRegex.containsMatchIn(text) &&
                    !plainNumberRegex.matches(text) &&
                    !timePattern.containsMatchIn(text) &&
                    !text.equals("aceptar", ignoreCase = true) &&
                    !text.equals("cerrar", ignoreCase = true) &&
                    !text.contains("ofrece tu tarifa", ignoreCase = true)
            }
            .map { it.lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ") }
            .distinct()
            .take(3)
            .joinToString("|")
            .take(80)
        return "${offer.pickupMeters}_${offer.fare.roundToInt()}_$descriptors"
    }

    fun formatKmPublic(km: Double): String = formatKm(km)

    fun formatRatePublic(rate: Double): String = formatRateDisplay(rate)

    /**
     * Normaliza la entrada viva de la casilla Valor por km aceptando separadores ('.' o ',').
     * Devuelve 0.0 si está vacía, es <= 0 o no es un número válido.
     */
    fun parsePositiveRateInput(raw: String?): Double {
        if (raw.isNullOrBlank()) return 0.0
        val cleaned = raw.trim()
            .replace(Regex("""[^\d.,]"""), "")
        if (cleaned.isEmpty()) return 0.0
        val parsed = parseLocalizedNumber(cleaned) ?: return 0.0
        return if (parsed.isFinite() && parsed > 0.0) parsed else 0.0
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
     * Selecciona la mejor tarjeta en lista general ("Solicitudes de viaje") cuyo pickup cumple `maxPickupKm`
     * para abrirla y leer recogida + trayecto completos.
     */
    fun selectBestPreviewCard(cards: List<ScannedOfferCard>): ScannedOfferCard? {
        return cards.asSequence()
            .filter { it.evaluation.action == OfferAction.OPEN_PREVIEW }
            .minWithOrNull(compareBy<ScannedOfferCard> { it.offer.pickupKm }.thenByDescending { it.offer.fare })
    }

    /**
     * Selecciona la mejor tarjeta candidata a contraoferta cuando ninguna cumple aceptación directa.
     */
    fun selectBestCounterOfferCard(cards: List<ScannedOfferCard>): ScannedOfferCard? {
        return cards.asSequence()
            .filter { it.evaluation.action == OfferAction.COUNTER_OFFER && it.evaluation.counterOfferAmount != null }
            .maxByOrNull { it.offer.ratePerKm }
    }

    private fun formatKm(km: Double): String {
        val safeKm = if (km.isFinite() && km >= 0.0) km else 0.0
        val rounded2 = (safeKm * 100.0).roundToInt() / 100.0
        return if (abs(rounded2 * 10.0 - (rounded2 * 10.0).roundToInt()) < 1e-6) {
            String.format(Locale.US, "%.1f", rounded2)
        } else {
            String.format(Locale.US, "%.2f", rounded2)
        }
    }

    private fun formatRateDisplay(rate: Double): String {
        if (!rate.isFinite() || rate <= 0.0) return "0"
        return if (abs(rate - rate.roundToInt()) < 1e-6) {
            rate.roundToInt().toString()
        } else {
            String.format(Locale.US, "%.1f", rate)
        }
    }

    private fun collectSnapshotTexts(node: OfferNodeSnapshot, out: MutableList<String>) {
        out.addAll(node.texts)
        for (child in node.children) {
            collectSnapshotTexts(child, out)
        }
    }

    internal fun parseLocalizedNumber(rawNumber: String): Double? {
        val cleaned = rawNumber.trim().replace("~", "").replace(" ", "")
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
