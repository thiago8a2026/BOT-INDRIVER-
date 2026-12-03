package com.indriverradar.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfferParserTest {

    @Test
    fun `computes totalMeters and enforces max(8000, totalMeters_km * 2200)`() {
        // 450m + 3500m = 3950m -> monto_por_distancia = (3950 / 1000.0) * 2200 = 8690 -> requerida = 8690
        val texts = listOf("450 m", "3,5 km", "COP 8.600", "Aceptar")
        val offer = OfferParser.parseFromTexts(texts)

        assertNotNull(offer)
        assertEquals(450, offer!!.pickupMeters)
        assertEquals(3500, offer.tripMeters)
        assertEquals(3950, offer.totalMeters)
        assertEquals(8600.0, offer.fare, 0.01)

        // Con 2200/km requiere 8690 -> 8600 se rechaza; 8700 se acepta
        assertFalse(OfferParser.evaluate(offer, BotSettings()).matches)
        val validOffer = OfferParser.parseFromTexts(listOf("450 m", "3,5 km", "COP 8.700"))!!
        assertTrue(OfferParser.evaluate(validOffer, BotSettings()).matches)
    }

    @Test
    fun `enforces mandatory 8000 floor on short trips even when ratePerKm is high`() {
        // 400m + 1600m = 2000m -> monto_por_distancia = 4400 -> piso obligatorio = 8000
        val shortLow = OfferParser.parseFromTexts(listOf("400 m", "1.6 km", "$7.500"))!!
        val shortExact = OfferParser.parseFromTexts(listOf("400 m", "1.6 km", "$8.000"))!!

        assertEquals(2000, shortLow.totalMeters)
        assertFalse(OfferParser.evaluate(shortLow, BotSettings()).matches)
        assertTrue(OfferParser.evaluate(shortExact, BotSettings()).matches)
    }

    @Test
    fun `parses dot decimal km and accepts uncapped high rate per km`() {
        val texts = listOf("0.4 km", "4.2 km", "$13.800", "Accept")
        val offer = OfferParser.parseFromTexts(texts)

        assertNotNull(offer)
        assertEquals(400, offer!!.pickupMeters)
        assertEquals(4200, offer.tripMeters)
        assertEquals(4600, offer.totalMeters)
        assertEquals(13800.0, offer.fare, 0.01)
        assertEquals(3000.0, offer.ratePerKm, 0.01)

        // 4600m -> (4.6 * 2200) = 10120; 13800 >= 10120
        val evaluation = OfferParser.evaluate(offer, BotSettings())
        assertTrue(evaluation.matches)
    }

    @Test
    fun `rejects offer exceeding maxPickupMeters`() {
        val texts = listOf("850 m", "4 km", "12000")
        val offer = OfferParser.parseFromTexts(texts)

        assertNotNull(offer)
        assertEquals(850, offer!!.pickupMeters)
        assertEquals(4000, offer.tripMeters)
        assertEquals(4850, offer.totalMeters)

        val evaluation = OfferParser.evaluate(offer, BotSettings(maxPickupMeters = 500))
        assertFalse(evaluation.matches)
    }

    @Test
    fun `scans multi-card sheet independently and picks highest ratePerKm matching filters`() {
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
            minRatePerKm = 2200.0,
            maxRatePerKm = 0.0
        )

        val cards = OfferParser.extractCardsFromSnapshot(recyclerRoot, settings)
        assertEquals(3, cards.size)
        assertFalse(cards[0].evaluation.matches)
        assertTrue(cards[1].evaluation.matches)
        assertTrue(cards[2].evaluation.matches)

        val best = OfferParser.selectBestCard(cards)
        assertNotNull(best)
        assertEquals(30, best!!.nodeId)
        assertEquals(3000, best.offer.totalMeters)
        assertEquals(3000.0, best.offer.ratePerKm, 0.01)
    }

    @Test
    fun `enforces max(8000, totalMeters * 2200_1000) and ignores maxRatePerKm`() {
        // 500m + 3500m = 4000m -> requerida = max(8000, 8800) = 8800
        val belowRequired = OfferParser.parseFromTexts(listOf("500 m", "3.5 km", "$8.700"))!!
        val exactRequired = OfferParser.parseFromTexts(listOf("500 m", "3.5 km", "$8.800"))!!
        val highFare = OfferParser.parseFromTexts(listOf("400 m", "3.6 km", "$25.000"))!!

        val settingsNoCounter = BotSettings(
            maxPickupMeters = 500,
            minRatePerKm = 2200.0,
            maxRatePerKm = 1500.0,
            counterOfferEnabled = false,
        )

        assertFalse(OfferParser.evaluate(belowRequired, settingsNoCounter).matches)
        assertEquals(OfferAction.REJECT, OfferParser.evaluate(belowRequired, settingsNoCounter).action)
        assertTrue(OfferParser.evaluate(exactRequired, settingsNoCounter).matches)
        assertEquals(OfferAction.ACCEPT, OfferParser.evaluate(exactRequired, settingsNoCounter).action)
        assertTrue(OfferParser.evaluate(highFare, settingsNoCounter).matches)
    }

    @Test
    fun `triggers counteroffer rounded up to 100 when within margin and rejects when too low or pickup too far`() {
        // 450m + 3500m = 3950m -> minimo_requerido = 8690 -> redondeado a 100 = 8700
        // Con margen 25%: piso contraoferta = 8690 * 0.75 = 6517.5
        val settings = BotSettings(
            maxPickupMeters = 500,
            minRatePerKm = 2200.0,
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )

        val counterCandidate = OfferParser.parseFromTexts(listOf("450 m", "3.5 km", "$7.000"))!!
        val counterEval = OfferParser.evaluate(counterCandidate, settings)
        assertFalse(counterEval.matches)
        assertEquals(OfferAction.COUNTER_OFFER, counterEval.action)
        assertEquals(8700, counterEval.counterOfferAmount)

        val tooLow = OfferParser.parseFromTexts(listOf("450 m", "3.5 km", "$5.500"))!!
        val lowEval = OfferParser.evaluate(tooLow, settings)
        assertFalse(lowEval.matches)
        assertEquals(OfferAction.REJECT, lowEval.action)
        assertEquals(null, lowEval.counterOfferAmount)

        // Recogida > maxPickupMeters nunca debe contraofertar
        val tooFarPickup = OfferParser.parseFromTexts(listOf("750 m", "3.2 km", "$7.500"))!!
        val farEval = OfferParser.evaluate(tooFarPickup, settings)
        assertEquals(OfferAction.REJECT, farEval.action)
        assertEquals(null, farEval.counterOfferAmount)

        // Múltiplo exacto no debe subir de 100 extra por imprecisión flotante
        assertEquals(8000, OfferParser.roundUpToHundred(8000.0))
        assertEquals(8800, OfferParser.roundUpToHundred(8800.0))
        assertEquals(8700, OfferParser.roundUpToHundred(8690.0))
    }

    @Test
    fun `selectBestCounterOfferCard picks highest rate candidate only when no ACCEPT exists`() {
        val cardLowCounter = OfferNodeSnapshot(
            nodeId = 11,
            texts = listOf("400 m", "3.6 km", "$7.000"),
            isClickable = true
        )
        val cardBetterCounter = OfferNodeSnapshot(
            nodeId = 12,
            texts = listOf("300 m", "2.7 km", "$7.200"),
            isClickable = true
        )
        val cardTooLow = OfferNodeSnapshot(
            nodeId = 13,
            texts = listOf("200 m", "1.8 km", "$4.000"),
            isClickable = true
        )
        val root = OfferNodeSnapshot(
            nodeId = 1,
            texts = listOf("Solicitudes"),
            children = listOf(cardLowCounter, cardBetterCounter, cardTooLow)
        )
        val settings = BotSettings(
            maxPickupMeters = 500,
            minRatePerKm = 2200.0,
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )

        val cards = OfferParser.extractCardsFromSnapshot(root, settings)
        assertEquals(null, OfferParser.selectBestCard(cards))
        val counterBest = OfferParser.selectBestCounterOfferCard(cards)
        assertNotNull(counterBest)
        assertEquals(12, counterBest!!.nodeId)
        assertEquals(8000, counterBest.evaluation.counterOfferAmount)
    }
}
