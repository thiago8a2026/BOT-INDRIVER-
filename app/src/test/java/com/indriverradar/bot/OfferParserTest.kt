package com.indriverradar.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfferParserTest {

    @Test
    fun `calculates requiredFare purely from totalMeters and ratePer1000m without fixed floor`() {
        val settings = BotSettings(
            maxPickupMeters = 2000,
            ratePer1000m = 2200.0,
            counterOfferEnabled = false,
        )

        // 4000 m -> requiredFare = (4000 / 1000.0) * 2200 = 8800
        val low4km = OfferParser.parseFromTexts(listOf("500 m", "3.5 km", "$8.700"))!!
        val exact4km = OfferParser.parseFromTexts(listOf("500 m", "3.5 km", "$8.800"))!!
        assertEquals(4000, low4km.totalMeters)
        assertEquals(8800.0, OfferParser.evaluate(low4km, settings).requiredFare, 0.01)
        assertEquals(OfferAction.REJECT, OfferParser.evaluate(low4km, settings).action)
        assertEquals("SKIP", OfferParser.evaluate(low4km, settings).decisionLabel)
        assertTrue(OfferParser.evaluate(exact4km, settings).matches)
        assertEquals("ACCEPT", OfferParser.evaluate(exact4km, settings).decisionLabel)

        // 1700 m + 10200 m = 11900 m -> requiredFare = 26180
        val low11_9km = OfferParser.parseFromTexts(listOf("1.7 km", "10.2 km", "$26.000"))!!
        val valid11_9km = OfferParser.parseFromTexts(listOf("1.7 km", "10.2 km", "$26.200"))!!
        assertEquals(1700, low11_9km.pickupMeters)
        assertEquals(10200, low11_9km.tripMeters)
        assertEquals(11900, low11_9km.totalMeters)
        assertEquals(26180.0, OfferParser.evaluate(low11_9km, settings).requiredFare, 0.01)
        assertEquals(OfferAction.REJECT, OfferParser.evaluate(low11_9km, settings).action)
        assertEquals(OfferAction.ACCEPT, OfferParser.evaluate(valid11_9km, settings).action)

        // Carrera corta sin piso fijo: 2000 m -> requiredFare = 4400
        val short2km = OfferParser.parseFromTexts(listOf("400 m", "1.6 km", "$4.500"))!!
        val shortEval = OfferParser.evaluate(short2km, settings)
        assertEquals(4400.0, shortEval.requiredFare, 0.01)
        assertEquals(OfferAction.ACCEPT, shortEval.action)
    }

    @Test
    fun `rejects offer exceeding maxPickupMeters without counteroffer`() {
        val settings = BotSettings(
            maxPickupMeters = 500,
            ratePer1000m = 2200.0,
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )

        val farPickup = OfferParser.parseFromTexts(listOf("850 m", "4 km", "$20.000"))!!
        val farEval = OfferParser.evaluate(farPickup, settings)
        assertFalse(farEval.matches)
        assertEquals(OfferAction.REJECT, farEval.action)
        assertEquals("SKIP", farEval.decisionLabel)
        assertEquals(null, farEval.counterOfferAmount)
    }

    @Test
    fun `triggers counteroffer rounded up to 100 when within margin and skips when below margin`() {
        // 1700 m + 10200 m = 11900 m -> requiredFare = 26180 -> ceil(26180/100)*100 = 26200
        // Margen 25%: 26180 * 0.75 = 19635
        val settings = BotSettings(
            maxPickupMeters = 2000,
            ratePer1000m = 2200.0,
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )

        val counterCandidate = OfferParser.parseFromTexts(listOf("1.7 km", "10.2 km", "$21.000"))!!
        val counterEval = OfferParser.evaluate(counterCandidate, settings)
        assertFalse(counterEval.matches)
        assertEquals(OfferAction.COUNTER_OFFER, counterEval.action)
        assertEquals("COUNTER", counterEval.decisionLabel)
        assertEquals(26200, counterEval.counterOfferAmount)

        val tooLow = OfferParser.parseFromTexts(listOf("1.7 km", "10.2 km", "$18.000"))!!
        val lowEval = OfferParser.evaluate(tooLow, settings)
        assertEquals(OfferAction.REJECT, lowEval.action)
        assertEquals("SKIP", lowEval.decisionLabel)
        assertEquals(null, lowEval.counterOfferAmount)

        // Exact multiples of 100 should remain exact
        assertEquals(8800, OfferParser.roundUpToHundred(8800.0))
        assertEquals(26200, OfferParser.roundUpToHundred(26180.0))
    }

    @Test
    fun `extracts nested card preserving outer pickup distance`() {
        val nestedCard = OfferNodeSnapshot(
            nodeId = 10,
            texts = listOf("450 m"),
            isClickable = true,
            children = listOf(
                OfferNodeSnapshot(
                    nodeId = 11,
                    texts = listOf("3,5 km", "$8.700")
                )
            )
        )
        val root = OfferNodeSnapshot(
            nodeId = 1,
            texts = listOf("Solicitudes"),
            children = listOf(nestedCard)
        )
        val settings = BotSettings(
            maxPickupMeters = 500,
            ratePer1000m = 2200.0,
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )

        val cards = OfferParser.extractCardsFromSnapshot(root, settings)
        assertEquals(1, cards.size)
        assertEquals(450, cards[0].offer.pickupMeters)
        assertEquals(3500, cards[0].offer.tripMeters)
        assertEquals(3950, cards[0].offer.totalMeters)
        // 3950 m -> requiredFare = 8690; offer 8700 >= 8690 -> ACCEPT
        assertEquals(OfferAction.ACCEPT, cards[0].evaluation.action)
    }

    @Test
    fun `scans multi-card sheet independently and picks highest ratePerKm`() {
        val card1ExcessPickup = OfferNodeSnapshot(
            nodeId = 10,
            texts = listOf("700 m", "2.0 km", "$9.000"),
            isClickable = true
        )
        val card2Valid = OfferNodeSnapshot(
            nodeId = 20,
            texts = emptyList(),
            isClickable = true,
            children = listOf(
                OfferNodeSnapshot(nodeId = 21, texts = listOf("400 m", "3,6 km")),
                OfferNodeSnapshot(nodeId = 22, texts = listOf("COP 9.200"))
            )
        )
        val card3Best = OfferNodeSnapshot(
            nodeId = 30,
            texts = listOf("300 m", "2.7 km", "$9.000"),
            isClickable = true
        )
        val recyclerRoot = OfferNodeSnapshot(
            nodeId = 1,
            texts = listOf("Solicitudes"),
            children = listOf(card1ExcessPickup, card2Valid, card3Best)
        )

        val settings = BotSettings(
            maxPickupMeters = 500,
            ratePer1000m = 2200.0,
        )

        val cards = OfferParser.extractCardsFromSnapshot(recyclerRoot, settings)
        assertEquals(3, cards.size)
        assertEquals(OfferAction.REJECT, cards[0].evaluation.action)
        assertEquals(OfferAction.ACCEPT, cards[1].evaluation.action)
        assertEquals(OfferAction.ACCEPT, cards[2].evaluation.action)

        val best = OfferParser.selectBestCard(cards)
        assertNotNull(best)
        assertEquals(30, best!!.nodeId)
        assertEquals(3000, best.offer.totalMeters)
    }

    @Test
    fun `rejects 1_7 km plus 11_0 km for COL 12200 and merges split card children`() {
        val settings = BotSettings(
            maxPickupMeters = 2000,
            ratePer1000m = 2200.0,
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )

        // Direct text list: 1.7 km + 11.0 km = 12700 m -> requiredFare = 27940 -> 12200 must REJECT (SKIP)
        val offer = OfferParser.parseFromTexts(listOf("1.7 km", "11.0 km", "COL$ 12.200"))!!
        assertEquals(1700, offer.pickupMeters)
        assertEquals(11000, offer.tripMeters)
        assertEquals(12700, offer.totalMeters)
        assertEquals(12200.0, offer.fare, 0.01)

        val eval = OfferParser.evaluate(offer, settings)
        assertEquals(27940.0, eval.requiredFare, 0.01)
        assertFalse(eval.matches)
        assertEquals(OfferAction.REJECT, eval.action)
        assertEquals("SKIP", eval.decisionLabel)

        // Split card snapshot where both halves show the same COL$ 12.200 fare
        val splitCardRoot = OfferNodeSnapshot(
            nodeId = 1,
            texts = emptyList(),
            isClickable = true,
            children = listOf(
                OfferNodeSnapshot(nodeId = 2, texts = listOf("1.7 km", "COL$ 12.200")),
                OfferNodeSnapshot(nodeId = 3, texts = listOf("11.0 km", "Aceptar por COL$ 12.200")),
            )
        )
        val extracted = OfferParser.extractCardsFromSnapshot(splitCardRoot, settings)
        assertEquals(1, extracted.size)
        assertEquals(12700, extracted[0].offer.totalMeters)
        assertEquals(27940.0, extracted[0].evaluation.requiredFare, 0.01)
        assertEquals(OfferAction.REJECT, extracted[0].evaluation.action)
        assertEquals(null, OfferParser.selectBestCard(extracted))
        assertEquals(null, OfferParser.selectBestCounterOfferCard(extracted))
        assertEquals(
            "12700m (12.7km) | Min:27940 | Of:12200 | SKIP",
            OfferParser.formatDebugSummary(extracted[0].offer, extracted[0].evaluation)
        )
    }

    @Test
    fun `stage1 to stage4 normalizes km and handles intermediate stops and optional service floor`() {
        val stopOffer = OfferParser.extractAndNormalize(
            listOf("500 m", "4,5 km", "1 parada intermedia", "COL$ 13.000")
        )!!
        assertEquals(500, stopOffer.pickupMeters)
        assertEquals(4500, stopOffer.tripMeters)
        assertEquals(5000, stopOffer.totalMeters)
        assertEquals(0.5, stopOffer.pickupKm, 0.001)
        assertEquals(4.5, stopOffer.tripKm, 0.001)
        assertEquals(5.0, stopOffer.totalKm, 0.001)
        assertTrue(stopOffer.hasIntermediateStop)

        // Stage 2 strict stop rejection
        val strictSettings = BotSettings(
            maxPickupMeters = 1000,
            ratePer1000m = 2200.0,
            rejectIntermediateStops = true,
            counterOfferEnabled = true,
        )
        val strictEval = OfferParser.evaluate(stopOffer, strictSettings)
        assertEquals(OfferAction.REJECT, strictEval.action)
        assertEquals("SKIP", strictEval.decisionLabel)
        assertEquals(null, strictEval.counterOfferAmount)

        // Stage 3 multiplier when intermediate stops are allowed (5000m * 2200 * 1.25 = 13750)
        val multiplierSettings = BotSettings(
            maxPickupMeters = 1000,
            ratePer1000m = 2200.0,
            rejectIntermediateStops = false,
            intermediateStopMultiplier = 1.25,
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )
        val multEval = OfferParser.evaluate(stopOffer, multiplierSettings)
        assertEquals(13750.0, multEval.requiredFare, 0.01)
        assertEquals(OfferAction.COUNTER_OFFER, multEval.action)
        assertEquals(13800, multEval.counterOfferAmount)
        assertEquals(
            "5000m (5.0km) | Min:13750 | Of:13000 | COUNTER",
            OfferParser.formatDebugSummary(stopOffer, multEval)
        )

        // Stage 3 service floor: Math.max(serviceFloor, minRequired)
        val floorSettings = BotSettings(
            maxPickupMeters = 1000,
            ratePer1000m = 2200.0,
            serviceFloorFare = 8000.0,
            counterOfferEnabled = false,
        )
        val shortOffer = OfferParser.extractAndNormalize(listOf("300 m", "1.7 km", "$7.500"))!!
        val shortEval = OfferParser.evaluate(shortOffer, floorSettings)
        assertEquals(8000.0, shortEval.requiredFare, 0.01)
        assertEquals(OfferAction.REJECT, shortEval.action)
        assertEquals(
            "2000m (2.0km) | Min:8000 | Of:7500 | SKIP",
            OfferParser.formatDebugSummary(shortOffer, shortEval)
        )
    }
}
