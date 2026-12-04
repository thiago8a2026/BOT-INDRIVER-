package com.indriverradar.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfferParserTest {

    @Test
    fun `calculates requiredFare exclusively from tripKm A to B without adding pickupKm`() {
        val settings = BotSettings(
            maxPickupKm = 2.0,
            ratePer1Km = 2200.0,
            counterOfferEnabled = false,
        )

        // Recogida "520 metro" -> 0.52 km (<= 2.0 km), Trayecto 3.5 km -> minRequired = 3.5 * 2200 = 7700
        val low3_5km = OfferParser.parseFromTexts(listOf("520 metro", "3.5 km", "$7.600"))!!
        val exact3_5km = OfferParser.parseFromTexts(listOf("520 metro", "3.5 km", "$7.700"))!!
        assertEquals(0.52, low3_5km.pickupKm, 0.001)
        assertEquals(3.5, low3_5km.tripKm, 0.001)
        assertEquals(7700.0, OfferParser.evaluate(low3_5km, settings).requiredFare, 0.01)
        assertEquals(OfferAction.REJECT, OfferParser.evaluate(low3_5km, settings).action)
        assertEquals("SKIP_PRICE", OfferParser.evaluate(low3_5km, settings).decisionLabel)
        assertTrue(OfferParser.evaluate(exact3_5km, settings).matches)
        assertEquals("ACCEPT", OfferParser.evaluate(exact3_5km, settings).decisionLabel)

        // ~1,7 km recogida + 11,2 km trayecto -> minRequired = 11.2 * 2200 = 24640 (SIN sumar 1.7 km)
        val low11_2km = OfferParser.parseFromTexts(listOf("~1,7 km", "11,2 km", "$24.500"))!!
        val valid11_2km = OfferParser.parseFromTexts(listOf("~1,7 km", "11,2 km", "$24.640"))!!
        assertEquals(1.7, low11_2km.pickupKm, 0.001)
        assertEquals(11.2, low11_2km.tripKm, 0.001)
        assertEquals(24640.0, OfferParser.evaluate(low11_2km, settings).requiredFare, 0.01)
        assertEquals(OfferAction.REJECT, OfferParser.evaluate(low11_2km, settings).action)
        assertEquals(OfferAction.ACCEPT, OfferParser.evaluate(valid11_2km, settings).action)
        assertEquals(
            "Rec:1.7km | A->B:11.2km | Rate:2200 | Cnt:0 | ACCEPT",
            OfferParser.formatDebugSummary(valid11_2km, OfferParser.evaluate(valid11_2km, settings))
        )
    }

    @Test
    fun `rejects offer exceeding maxPickupKm with SKIP_PICKUP without counteroffer`() {
        val settings = BotSettings(
            maxPickupKm = 0.5,
            ratePer1Km = 2200.0,
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )

        val farPickup = OfferParser.parseFromTexts(listOf("520 metro", "4 km", "$20.000"))!!
        assertEquals(0.52, farPickup.pickupKm, 0.001)
        val farEval = OfferParser.evaluate(farPickup, settings)
        assertFalse(farEval.matches)
        assertEquals(OfferAction.REJECT, farEval.action)
        assertEquals("SKIP_PICKUP", farEval.decisionLabel)
        assertEquals(null, farEval.counterOfferAmount)
    }

    @Test
    fun `general list rule filters pickup-only cards by maxPickupKm and preserves fingerprint`() {
        val settings = BotSettings(
            maxPickupKm = 1.5,
            ratePer1Km = 2200.0,
            counterOfferEnabled = true,
        )

        val farPreview = OfferParser.parseFromTexts(listOf("~3,6 km", "COL$ 14.000"))!!
        assertTrue(farPreview.isPickupOnlyPreview)
        assertEquals(3.6, farPreview.pickupKm, 0.001)
        val farEval = OfferParser.evaluate(farPreview, settings)
        assertEquals(OfferAction.REJECT, farEval.action)
        assertEquals("SKIP_PICKUP", farEval.decisionLabel)
        assertFalse(farEval.matches)
        assertEquals(
            "Rec:3.6km | A->B:0.0km | Rate:2200 | Cnt:0 | SKIP_PICKUP",
            OfferParser.formatDebugSummary(farPreview, farEval)
        )

        val nearTexts = listOf("~1,2 km", "Calle 45 #12-30", "Juan", "COL$ 14.000")
        val nearPreview = OfferParser.parseFromTexts(nearTexts)!!
        assertTrue(nearPreview.isPickupOnlyPreview)
        assertEquals(1.2, nearPreview.pickupKm, 0.001)
        val nearEval = OfferParser.evaluate(nearPreview, settings)
        assertEquals(OfferAction.OPEN_PREVIEW, nearEval.action)
        assertEquals("OPEN", nearEval.decisionLabel)
        assertFalse(nearEval.matches)
        assertEquals(
            "Rec:1.2km | A->B:0.0km | Rate:2200 | Cnt:0 | OPEN",
            OfferParser.formatDebugSummary(nearPreview, nearEval)
        )
        assertEquals(
            "1200_14000_calle 45 #12-30|juan",
            OfferParser.buildCardFingerprint(nearPreview, nearTexts)
        )
    }

    @Test
    fun `triggers counteroffer rounded up to 100 even when more than 25 percent below minRequired`() {
        val settings = BotSettings(
            maxPickupKm = 2.0,
            ratePer1Km = 2200.0,
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )

        val counterCandidate = OfferParser.parseFromTexts(listOf("1.7 km", "11.2 km", "$20.000"))!!
        val counterEval = OfferParser.evaluate(counterCandidate, settings)
        assertFalse(counterEval.matches)
        assertEquals(24640.0, counterEval.requiredFare, 0.01)
        assertEquals(OfferAction.COUNTER_OFFER, counterEval.action)
        assertEquals("COUNTER", counterEval.decisionLabel)
        assertEquals(24700, counterEval.counterOfferAmount)
        assertEquals(
            "Rec:1.7km | A->B:11.2km | Rate:2200 | Cnt:24700 | COUNTER",
            OfferParser.formatDebugSummary(counterCandidate, counterEval)
        )

        // Incluso más de 25% por debajo de 24640 (ej. $15.000) debe intentar contraoferta por $24.700
        val deepBelow = OfferParser.parseFromTexts(listOf("1.7 km", "11.2 km", "$15.000"))!!
        val deepEval = OfferParser.evaluate(deepBelow, settings)
        assertEquals(OfferAction.COUNTER_OFFER, deepEval.action)
        assertEquals("COUNTER", deepEval.decisionLabel)
        assertEquals(24700, deepEval.counterOfferAmount)
        assertEquals(
            "Rec:1.7km | A->B:11.2km | Rate:2200 | Cnt:24700 | COUNTER",
            OfferParser.formatDebugSummary(deepBelow, deepEval)
        )

        // Solo cuando la contraoferta está desactivada devuelve SKIP_PRICE
        val disabledCounterSettings = settings.copy(counterOfferEnabled = false)
        val disabledEval = OfferParser.evaluate(deepBelow, disabledCounterSettings)
        assertEquals(OfferAction.REJECT, disabledEval.action)
        assertEquals("SKIP_PRICE", disabledEval.decisionLabel)
        assertEquals(null, disabledEval.counterOfferAmount)

        assertEquals(8800, OfferParser.roundUpToHundred(8800.0))
        assertEquals(24700, OfferParser.roundUpToHundred(24640.0))
    }

    @Test
    fun `extracts nested card preserving outer pickup distance and evaluating by tripKm`() {
        val nestedCard = OfferNodeSnapshot(
            nodeId = 10,
            texts = listOf("450 m"),
            isClickable = true,
            children = listOf(
                OfferNodeSnapshot(
                    nodeId = 11,
                    texts = listOf("3,5 km", "$7.800")
                )
            )
        )
        val root = OfferNodeSnapshot(
            nodeId = 1,
            texts = listOf("Solicitudes"),
            children = listOf(nestedCard)
        )
        val settings = BotSettings(
            maxPickupKm = 0.5,
            ratePer1Km = 2200.0,
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )

        val cards = OfferParser.extractCardsFromSnapshot(root, settings)
        assertEquals(1, cards.size)
        assertEquals(0.45, cards[0].offer.pickupKm, 0.001)
        assertEquals(3.5, cards[0].offer.tripKm, 0.001)
        assertEquals(7700.0, cards[0].evaluation.requiredFare, 0.01)
        assertEquals(OfferAction.ACCEPT, cards[0].evaluation.action)
    }

    @Test
    fun `scans multi-card sheet independently and picks highest fare per tripKm`() {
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
            maxPickupKm = 0.5,
            ratePer1Km = 2200.0,
        )

        val cards = OfferParser.extractCardsFromSnapshot(recyclerRoot, settings)
        assertEquals(3, cards.size)
        assertEquals(OfferAction.REJECT, cards[0].evaluation.action)
        assertEquals("SKIP_PICKUP", cards[0].evaluation.decisionLabel)
        assertEquals(OfferAction.ACCEPT, cards[1].evaluation.action)
        assertEquals(OfferAction.ACCEPT, cards[2].evaluation.action)

        val best = OfferParser.selectBestCard(cards)
        assertNotNull(best)
        assertEquals(30, best!!.nodeId)
        assertEquals(2.7, best.offer.tripKm, 0.001)
    }

    @Test
    fun `never accepts 1_7 km plus 11_0 km for COL 12200 and merges split card children`() {
        val noCounterSettings = BotSettings(
            maxPickupKm = 2.0,
            ratePer1Km = 2200.0,
            counterOfferEnabled = false,
        )
        val counterSettings = noCounterSettings.copy(
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )

        val offer = OfferParser.parseFromTexts(listOf("1.7 km", "11.0 km", "COL$ 12.200"))!!
        assertEquals(1.7, offer.pickupKm, 0.001)
        assertEquals(11.0, offer.tripKm, 0.001)
        assertEquals(12200.0, offer.fare, 0.01)

        val rejectedEval = OfferParser.evaluate(offer, noCounterSettings)
        assertEquals(24200.0, rejectedEval.requiredFare, 0.01)
        assertFalse(rejectedEval.matches)
        assertEquals(OfferAction.REJECT, rejectedEval.action)
        assertEquals("SKIP_PRICE", rejectedEval.decisionLabel)

        val counterEval = OfferParser.evaluate(offer, counterSettings)
        assertEquals(24200.0, counterEval.requiredFare, 0.01)
        assertFalse(counterEval.matches)
        assertEquals(OfferAction.COUNTER_OFFER, counterEval.action)
        assertEquals(24200, counterEval.counterOfferAmount)
        assertEquals("COUNTER", counterEval.decisionLabel)

        val splitCardRoot = OfferNodeSnapshot(
            nodeId = 1,
            texts = emptyList(),
            isClickable = true,
            children = listOf(
                OfferNodeSnapshot(nodeId = 2, texts = listOf("1.7 km", "COL$ 12.200")),
                OfferNodeSnapshot(nodeId = 3, texts = listOf("11.0 km", "Aceptar por COL$ 12.200")),
            )
        )
        val extracted = OfferParser.extractCardsFromSnapshot(splitCardRoot, counterSettings)
        assertEquals(1, extracted.size)
        assertEquals(11.0, extracted[0].offer.tripKm, 0.001)
        assertEquals(24200.0, extracted[0].evaluation.requiredFare, 0.01)
        assertEquals(OfferAction.COUNTER_OFFER, extracted[0].evaluation.action)
        assertEquals(24200, extracted[0].evaluation.counterOfferAmount)
        assertEquals(null, OfferParser.selectBestCard(extracted))
        assertNotNull(OfferParser.selectBestCounterOfferCard(extracted))
        assertEquals(
            "Rec:1.7km | A->B:11.0km | Rate:2200 | Cnt:24200 | COUNTER",
            OfferParser.formatDebugSummary(extracted[0].offer, extracted[0].evaluation)
        )
    }

    @Test
    fun `handles intermediate stops as SKIP_STOP and optional service floor based on tripKm`() {
        val stopOffer = OfferParser.extractAndNormalize(
            listOf("500 m", "4,5 km", "1 parada intermedia", "COL$ 11.500")
        )!!
        assertEquals(0.5, stopOffer.pickupKm, 0.001)
        assertEquals(4.5, stopOffer.tripKm, 0.001)
        assertTrue(stopOffer.hasIntermediateStop)

        val strictSettings = BotSettings(
            maxPickupKm = 1.0,
            ratePer1Km = 2200.0,
            rejectIntermediateStops = true,
            counterOfferEnabled = true,
        )
        val strictEval = OfferParser.evaluate(stopOffer, strictSettings)
        assertEquals(OfferAction.REJECT, strictEval.action)
        assertEquals("SKIP_STOP", strictEval.decisionLabel)
        assertEquals(null, strictEval.counterOfferAmount)

        val multiplierSettings = BotSettings(
            maxPickupKm = 1.0,
            ratePer1Km = 2200.0,
            rejectIntermediateStops = false,
            intermediateStopMultiplier = 1.25,
            counterOfferEnabled = true,
            counterOfferMaxMarginPercent = 25,
        )
        val multEval = OfferParser.evaluate(stopOffer, multiplierSettings)
        assertEquals(12375.0, multEval.requiredFare, 0.01)
        assertEquals(OfferAction.COUNTER_OFFER, multEval.action)
        assertEquals(12400, multEval.counterOfferAmount)
        assertEquals(
            "Rec:0.5km | A->B:4.5km | Rate:2200 | Cnt:12400 | COUNTER",
            OfferParser.formatDebugSummary(stopOffer, multEval)
        )

        val floorSettings = BotSettings(
            maxPickupKm = 1.0,
            ratePer1Km = 2200.0,
            serviceFloorFare = 8000.0,
            counterOfferEnabled = false,
        )
        val shortOffer = OfferParser.extractAndNormalize(listOf("300 m", "1.7 km", "$7.500"))!!
        val shortEval = OfferParser.evaluate(shortOffer, floorSettings)
        assertEquals(8000.0, shortEval.requiredFare, 0.01)
        assertEquals(OfferAction.REJECT, shortEval.action)
        assertEquals("SKIP_PRICE", shortEval.decisionLabel)
        assertEquals(
            "Rec:0.3km | A->B:1.7km | Rate:2200 | Cnt:0 | SKIP_PRICE",
            OfferParser.formatDebugSummary(shortOffer, shortEval)
        )

        // Multiplicador en 1.0 no altera A->B * valor por km, y piso $8.000 aplica después del multiplicador
        val unitMultiplierSettings = multiplierSettings.copy(
            intermediateStopMultiplier = 1.0,
            serviceFloorFare = 8000.0,
        )
        val unitMultEval = OfferParser.evaluate(stopOffer, unitMultiplierSettings)
        assertEquals(9900.0, unitMultEval.requiredFare, 0.01)
        assertEquals(OfferAction.ACCEPT, unitMultEval.action)

        val shortStopOffer = OfferParser.extractAndNormalize(
            listOf("400 m", "2.0 km", "1 parada intermedia", "$6.000")
        )!!
        val postMultFloorEval = OfferParser.evaluate(
            shortStopOffer,
            multiplierSettings.copy(ratePer1Km = 2500.0, serviceFloorFare = 8000.0)
        )
        // 2.0 * 2500 * 1.25 = 6250 < piso 8000 -> piso 8000 aplica DESPUÉS del multiplicador
        assertEquals(8000.0, postMultFloorEval.requiredFare, 0.01)
        assertEquals(8000, postMultFloorEval.counterOfferAmount)
    }

    @Test
    fun `rejects with SIN_TARIFA_KM when ratePer1Km is zero or empty and normalizes rate separators`() {
        assertEquals(2500.0, OfferParser.parsePositiveRateInput("2.500"), 0.01)
        assertEquals(2500.0, OfferParser.parsePositiveRateInput("2,500"), 0.01)
        assertEquals(2500.0, OfferParser.parsePositiveRateInput("2500"), 0.01)
        assertEquals(0.0, OfferParser.parsePositiveRateInput(""), 0.01)
        assertEquals(0.0, OfferParser.parsePositiveRateInput("0"), 0.01)
        assertEquals(0.0, OfferParser.parsePositiveRateInput("abc"), 0.01)

        val offer = OfferParser.parseFromTexts(listOf("500 m", "4.0 km", "$12.000"))!!
        val zeroRateSettings = BotSettings(maxPickupKm = 1.5, ratePer1Km = 0.0, counterOfferEnabled = true)
        val eval = OfferParser.evaluate(offer, zeroRateSettings)
        assertEquals(OfferAction.REJECT, eval.action)
        assertEquals("SIN_TARIFA_KM", eval.decisionLabel)
        assertEquals(null, eval.counterOfferAmount)
        assertEquals(
            "Rec:0.5km | A->B:4.0km | Rate:0 | Cnt:0 | SIN_TARIFA_KM",
            OfferParser.formatDebugSummary(offer, eval)
        )
    }

    @Test
    fun `handles zero meter pickup or missing A to B without discarding real trip distance`() {
        val zeroPickupWithTrip = OfferParser.parseFromTexts(listOf("~0 metro", "5,2 km", "COL$ 14.000"))!!
        assertFalse(zeroPickupWithTrip.isPickupOnlyPreview)
        assertEquals(0.0, zeroPickupWithTrip.pickupKm, 0.001)
        assertEquals(5.2, zeroPickupWithTrip.tripKm, 0.001)

        val eval = OfferParser.evaluate(
            zeroPickupWithTrip,
            BotSettings(maxPickupKm = 1.5, ratePer1Km = 2500.0, counterOfferEnabled = true)
        )
        assertEquals(13000.0, eval.requiredFare, 0.01)
        assertEquals(OfferAction.ACCEPT, eval.action)

        val zeroTripCard = OfferParser.parseFromTexts(listOf("400 m", "~0 metro", "$9.000"))!!
        assertEquals(0.4, zeroTripCard.pickupKm, 0.001)
        assertEquals(0.0, zeroTripCard.tripKm, 0.001)
    }
}

