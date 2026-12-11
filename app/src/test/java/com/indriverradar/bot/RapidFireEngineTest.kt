package com.indriverradar.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RapidFireEngineTest {

    @Test
    fun `target package filter matches strictly when configured`() {
        assertFalse(RapidFireEngine.isTargetPackageMatch("", "com.app.servicios", "com.app.servicios"))
        assertFalse(
            RapidFireEngine.isTargetPackageMatch(
                "com.app.servicios",
                "sinet.startup.inDriver",
                "sinet.startup.inDriver"
            )
        )
        assertTrue(RapidFireEngine.isTargetPackageMatch(" com.app.servicios ", "com.app.servicios", null))
        assertTrue(RapidFireEngine.isTargetPackageMatch("com.app.servicios", null, "com.app.servicios"))
    }

    @Test
    fun `cooldown enforces standardized 80-120 ms anti-bounce window`() {
        assertTrue(RapidFireEngine.isCooldownElapsed(nowMs = 5000L, lastShotMs = 0L, cooldownMs = 100L))
        assertFalse(RapidFireEngine.isCooldownElapsed(nowMs = 5080L, lastShotMs = 5000L, cooldownMs = 100L))
        assertTrue(RapidFireEngine.isCooldownElapsed(nowMs = 5100L, lastShotMs = 5000L, cooldownMs = 100L))
        // Clamp inferior a 80 ms si se pasa un valor menor
        assertFalse(RapidFireEngine.isCooldownElapsed(nowMs = 5050L, lastShotMs = 5000L, cooldownMs = 10L))
        assertTrue(RapidFireEngine.isCooldownElapsed(nowMs = 5080L, lastShotMs = 5000L, cooldownMs = 10L))
    }

    @Test
    fun `matches node by viewId suffix or text keywords`() {
        val keywords = RapidFireEngine.parseTriggerKeywords("Aceptar, Tomar servicio | SERVICIO DISPONIBLE")
        assertEquals(listOf("Aceptar", "Tomar servicio", "SERVICIO DISPONIBLE"), keywords)

        assertTrue(
            RapidFireEngine.matchesNodeCriteria(
                nodeText = "Ir atrás",
                nodeContentDesc = null,
                nodeViewId = "com.app.servicios:id/btn_accept",
                configuredViewId = "btn_accept",
                keywords = keywords
            )
        )
        assertTrue(
            RapidFireEngine.matchesNodeCriteria(
                nodeText = "Tomar servicio ahora",
                nodeContentDesc = null,
                nodeViewId = null,
                configuredViewId = "",
                keywords = keywords
            )
        )
        assertFalse(
            RapidFireEngine.matchesNodeCriteria(
                nodeText = "Cancelar",
                nodeContentDesc = "Cerrar",
                nodeViewId = "com.app.servicios:id/btn_cancel",
                configuredViewId = "btn_accept",
                keywords = keywords
            )
        )
    }

    @Test
    fun `standardized agile defaults apply to both bots without long lockouts`() {
        assertEquals(BotProfile.INDRIVER, BotProfile.fromStorage(null))
        assertEquals(BotProfile.INDRIVER, BotProfile.fromStorage("unknown"))
        assertEquals(BotProfile.RAPID_FIRE, BotProfile.fromStorage("rapid_fire"))

        val defaults = BotSettings()
        assertEquals(BotProfile.RAPID_FIRE, defaults.activeProfile)
        assertEquals(BotConfig.PROFILE_RAPID_FIRE, defaults.activeProfileId)
        assertEquals(1.5, defaults.maxPickupKm, 0.001)
        assertEquals(0.0, defaults.ratePer1Km, 0.01)
        assertEquals(0L, defaults.minDelayMs)
        assertEquals(0L, defaults.maxDelayMs)
        assertEquals(100L, defaults.rapidCooldownMs)
        assertEquals(8L, defaults.rapidGestureDurationMs)
        assertEquals(30_000L, defaults.rapidLockoutCooldownMs)
        assertEquals(30_000L, BotConfig.INDRIVER_UNAVAILABLE_LOCKOUT_MS)
        assertTrue(defaults.counterOfferEnabled)
        assertEquals(25, defaults.counterOfferMaxMarginPercent)
        assertFalse(defaults.rapidEnableOptionalFilters)
    }

    @Test
    fun `top service alert triggers on DRIVER TU TAXI BGA or target package alert and ignores NO DISPONIBLE`() {
        val keywords = RapidFireEngine.parseTriggerKeywords("Aceptar,Tomar,SERVICIO DISPONIBLE")

        assertTrue(
            RapidFireEngine.isTopServiceAlert(
                texts = listOf("DRIVER TU TAXI BGA", "SERVICIO DISPONIBLE"),
                eventPackage = "com.android.systemui",
                configuredTargetPackage = "com.p1000.driver",
                keywords = keywords
            )
        )
        assertTrue(
            RapidFireEngine.isTopServiceAlert(
                texts = listOf("Nuevo servicio cerca"),
                eventPackage = "com.p1000.driver",
                configuredTargetPackage = "com.p1000.driver",
                keywords = keywords
            )
        )
        assertFalse(
            RapidFireEngine.isTopServiceAlert(
                texts = listOf("DRIVER TU TAXI BGA", "NO DISPONIBLE"),
                eventPackage = "com.android.systemui",
                configuredTargetPackage = "com.p1000.driver",
                keywords = keywords
            )
        )
        assertTrue(RapidFireEngine.containsUnavailableState(listOf("Aviso", "NO DISPONIBLE ahora")))
    }

    @Test
    fun `agile lockout blocks only during configured ms window`() {
        assertFalse(RapidFireEngine.isLockoutActive(nowMs = 10_000L, lockoutUntilMs = 0L))
        assertTrue(RapidFireEngine.isLockoutActive(nowMs = 12_000L, lockoutUntilMs = 14_000L))
        assertFalse(RapidFireEngine.isLockoutActive(nowMs = 14_000L, lockoutUntilMs = 14_000L))
    }

    @Test
    fun `optional filters never block valid alerts when switch is off`() {
        val farOfferTexts = listOf("3.5 km recogida", "2.0 km viaje", "$3.000")
        val fastDefaults = BotSettings(
            activeProfile = BotProfile.RAPID_FIRE,
            rapidEnableOptionalFilters = false,
            maxPickupKm = 0.5
        )
        assertTrue(RapidFireEngine.passesOptionalFilters(farOfferTexts, fastDefaults))

        val filteredSettings = fastDefaults.copy(rapidEnableOptionalFilters = true)
        assertFalse(RapidFireEngine.passesOptionalFilters(farOfferTexts, filteredSettings))

        val rangeSettings = BotSettings(
            rapidEnableOptionalFilters = true,
            maxPickupKm = 1.5,
            minTripKm = 2.0,
            maxTripKm = 8.0,
            minFare = 8000.0,
            maxFare = 25000.0
        )
        assertTrue(RapidFireEngine.passesOptionalFilters(listOf("1.2 km", "4.5 km", "$12.000"), rangeSettings))
        assertFalse(RapidFireEngine.passesOptionalFilters(listOf("1.2 km", "1.5 km", "$12.000"), rangeSettings))
        assertFalse(RapidFireEngine.passesOptionalFilters(listOf("1.2 km", "9.5 km", "$12.000"), rangeSettings))
        assertFalse(RapidFireEngine.passesOptionalFilters(listOf("1.2 km", "4.5 km", "$6.000"), rangeSettings))
        assertFalse(RapidFireEngine.passesOptionalFilters(listOf("1.2 km", "4.5 km", "$30.000"), rangeSettings))
        assertFalse(RapidFireEngine.passesOptionalFilters(listOf("2.2 km recogida"), rangeSettings))
        assertTrue(RapidFireEngine.passesOptionalFilters(listOf("900 m recogida", "3.5 km viaje"), rangeSettings))

        assertTrue(RapidFireEngine.isPostCaptureText("Confirmar Servicio"))
        assertTrue(RapidFireEngine.isPostCaptureText("Servicio asignado • En camino"))
        assertFalse(RapidFireEngine.isPostCaptureText("SERVICIO DISPONIBLE • Aceptar"))
    }
}
