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
        assertEquals(3, defaults.rapidArrivalMinutes)
        assertEquals(3, BotConfig.normalizeArrivalMinutes(3))
        assertEquals(5, BotConfig.normalizeArrivalMinutes(5))
        assertEquals(7, BotConfig.normalizeArrivalMinutes(7))
        assertEquals(3, BotConfig.normalizeArrivalMinutes(4))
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
        assertTrue(RapidFireEngine.containsUnavailableState(listOf("QUEDAS BANEADO POR 30 SEGUNDOS")))
    }

    @Test
    fun `agile lockout blocks only during configured ms window`() {
        assertFalse(RapidFireEngine.isLockoutActive(nowMs = 10_000L, lockoutUntilMs = 0L))
        assertTrue(RapidFireEngine.isLockoutActive(nowMs = 12_000L, lockoutUntilMs = 14_000L))
        assertFalse(RapidFireEngine.isLockoutActive(nowMs = 14_000L, lockoutUntilMs = 14_000L))
    }

    @Test
    fun `pickup filter enforces maxPickupKm and matches P1000 confirm, active ride, and standby screens`() {
        val farOfferTexts = listOf("3.5 km recogida", "2.0 km viaje", "$3.000")
        val offSettings = BotSettings(
            activeProfile = BotProfile.RAPID_FIRE,
            maxPickupKm = 0.0
        )
        assertTrue(RapidFireEngine.passesPickupFilter(farOfferTexts, offSettings))

        val limitSettings = offSettings.copy(maxPickupKm = 1.5)
        assertFalse(RapidFireEngine.passesPickupFilter(farOfferTexts, limitSettings))
        assertFalse(RapidFireEngine.passesPickupFilter(listOf("2.2 km recogida"), limitSettings))
        assertTrue(RapidFireEngine.passesPickupFilter(listOf("1.2 km recogida"), limitSettings))
        assertTrue(RapidFireEngine.passesPickupFilter(listOf("900 m recogida", "3.5 km viaje"), limitSettings))
        assertTrue(RapidFireEngine.passesPickupFilter(listOf("NUEVO SERVICIO"), limitSettings))

        assertTrue(RapidFireEngine.isConfirmServiceText("Confirmar Servicio"))
        assertFalse(RapidFireEngine.isPostCaptureText("Confirmar Servicio"))
        assertTrue(RapidFireEngine.isPostCaptureText("Recoger al Cliente"))
        assertTrue(RapidFireEngine.isPostCaptureText("Servicio asignado • En camino"))
        assertTrue(RapidFireEngine.isPostCaptureText("Servicio tomado"))
        assertFalse(RapidFireEngine.isPostCaptureText("SERVICIO DISPONIBLE • Aceptar"))

        assertEquals(3, RapidFireEngine.parseArrivalMinuteOption("3", null))
        assertEquals(5, RapidFireEngine.parseArrivalMinuteOption("5 min", null))
        assertEquals(7, RapidFireEngine.parseArrivalMinuteOption(null, "7 minutos"))
        assertEquals(null, RapidFireEngine.parseArrivalMinuteOption("Calle 35", null))
        assertEquals(null, RapidFireEngine.parseArrivalMinuteOption("3.5 km", null))

        assertTrue(RapidFireEngine.isAvailableListTexts(listOf("Servicios Disponibles", "DISPONIBLE")))
        assertFalse(RapidFireEngine.isAvailableListTexts(listOf("SERVICIO DISPONIBLE", "Aceptar")))
        assertFalse(RapidFireEngine.isAvailableListTexts(listOf("Servicios Disponibles", "NO DISPONIBLE")))
    }
}
