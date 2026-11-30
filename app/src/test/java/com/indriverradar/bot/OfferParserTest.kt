package com.indriverradar.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfferParserTest {

    @Test
    fun `parses pickup meters, km with comma, and COP currency fare`() {
        val texts = listOf("450 m", "3,5 km", "COP 7.500", "Aceptar")
        val offer = OfferParser.parseFromTexts(texts)

        assertNotNull(offer)
        assertEquals(450, offer!!.pickupMeters)
        assertEquals(3500, offer.tripMeters)
        assertEquals(7500.0, offer.fare, 0.01)
        assertEquals(2142.85, offer.ratePerKm, 0.1)

        val evaluation = OfferParser.evaluate(offer, BotSettings())
        assertTrue(evaluation.matches)
    }

    @Test
    fun `parses dot decimal km and dollar fare`() {
        val texts = listOf("0.4 km", "4.2 km", "$8.400", "Accept")
        val offer = OfferParser.parseFromTexts(texts)

        assertNotNull(offer)
        assertEquals(400, offer!!.pickupMeters)
        assertEquals(4200, offer.tripMeters)
        assertEquals(8400.0, offer.fare, 0.01)
        assertEquals(2000.0, offer.ratePerKm, 0.01)

        val evaluation = OfferParser.evaluate(offer, BotSettings())
        assertTrue(evaluation.matches)
    }

    @Test
    fun `rejects offer exceeding maxPickupMeters`() {
        val texts = listOf("850 m", "4 km", "8000")
        val offer = OfferParser.parseFromTexts(texts)

        assertNotNull(offer)
        assertEquals(850, offer!!.pickupMeters)
        assertEquals(4000, offer.tripMeters)
        assertEquals(8000.0, offer.fare, 0.01)

        val evaluation = OfferParser.evaluate(offer, BotSettings(maxPickupMeters = 500))
        assertFalse(evaluation.matches)
    }
}
