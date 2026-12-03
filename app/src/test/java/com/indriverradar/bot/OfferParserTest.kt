package com.indriverradar.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfferParserTest {

    @Test
    fun `computes totalMeters and ratePerKm purely in meters`() {
        val texts = listOf("450 m", "3,5 km", "COP 7.500", "Aceptar")
        val offer = OfferParser.parseFromTexts(texts)

        assertNotNull(offer)
        assertEquals(450, offer!!.pickupMeters)
        assertEquals(3500, offer.tripMeters)
        assertEquals(3950, offer.totalMeters)
        assertEquals(7500.0, offer.fare, 0.01)
        assertEquals((7500.0 / 3950.0) * 1000.0, offer.ratePerKm, 0.01)

        // Con mínimo 2000/km se rechaza (1898.73 < 2000), pero con mínimo 1800/km se acepta
        assertFalse(OfferParser.evaluate(offer, BotSettings(minRatePerKm = 2000.0)).matches)
        assertTrue(OfferParser.evaluate(offer, BotSettings(minRatePerKm = 1800.0)).matches)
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
                OfferNodeSnapshot(nodeId = 22, texts = listOf("COP 8.000"))
            )
        )
        val card3Best = OfferNodeSnapshot(
            nodeId = 30,
            texts = listOf("300 m", "2.7 km", "$7.500"),
            isClickable = true
        )
        val recyclerRoot = OfferNodeSnapshot(
            nodeId = 1,
            texts = listOf("Solicitudes"),
            children = listOf(card1ExcessPickup, card2Valid, card3Best)
        )

        val settings = BotSettings(
            maxPickupMeters = 500,
            minRatePerKm = 2000.0,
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
        assertEquals(2500.0, best.offer.ratePerKm, 0.01)
    }

    @Test
    fun `enforces minRatePerKm floor on total meters and ignores maxRatePerKm`() {
        val exactFloorTexts = listOf("500 m", "3.5 km", "$8.000")
        val exactOffer = OfferParser.parseFromTexts(exactFloorTexts)!!
        assertEquals(4000, exactOffer.totalMeters)
        assertEquals(2000.0, exactOffer.ratePerKm, 0.01)

        val belowFloorTexts = listOf("500 m", "3.5 km", "$7.900")
        val belowOffer = OfferParser.parseFromTexts(belowFloorTexts)!!
        assertEquals(1975.0, belowOffer.ratePerKm, 0.01)

        val highFareTexts = listOf("400 m", "3.6 km", "$20.000")
        val highOffer = OfferParser.parseFromTexts(highFareTexts)!!
        assertEquals(5000.0, highOffer.ratePerKm, 0.01)

        val settingsWithCap = BotSettings(
            maxPickupMeters = 500,
            minRatePerKm = 2000.0,
            maxRatePerKm = 1500.0,
        )

        assertTrue(OfferParser.evaluate(exactOffer, settingsWithCap).matches)
        assertFalse(OfferParser.evaluate(belowOffer, settingsWithCap).matches)
        assertTrue(OfferParser.evaluate(highOffer, settingsWithCap).matches)
    }
}
