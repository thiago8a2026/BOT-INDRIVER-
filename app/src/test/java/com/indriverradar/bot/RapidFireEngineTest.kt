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
    fun `cooldown prevents rapid re-trigger before configured ms without 250ms floor`() {
        assertTrue(RapidFireEngine.isCooldownElapsed(nowMs = 5000L, lastShotMs = 0L, cooldownMs = 120L))
        assertFalse(RapidFireEngine.isCooldownElapsed(nowMs = 5080L, lastShotMs = 5000L, cooldownMs = 120L))
        assertTrue(RapidFireEngine.isCooldownElapsed(nowMs = 5120L, lastShotMs = 5000L, cooldownMs = 120L))
        assertTrue(RapidFireEngine.isCooldownElapsed(nowMs = 5001L, lastShotMs = 5000L, cooldownMs = 0L))
    }

    @Test
    fun `matches node by viewId suffix or text keywords`() {
        val keywords = RapidFireEngine.parseTriggerKeywords("Aceptar, Tomar servicio | Confirmar")
        assertEquals(listOf("Aceptar", "Tomar servicio", "Confirmar"), keywords)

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
    fun `profile parsing and default Rapid Fire settings remain isolated from inDriver defaults`() {
        assertEquals(BotProfile.INDRIVER, BotProfile.fromStorage(null))
        assertEquals(BotProfile.INDRIVER, BotProfile.fromStorage("unknown"))
        assertEquals(BotProfile.RAPID_FIRE, BotProfile.fromStorage("rapid_fire"))

        val defaults = BotSettings()
        assertEquals(BotProfile.INDRIVER, defaults.activeProfile)
        assertEquals(500, defaults.maxPickupMeters)
        assertEquals(120L, defaults.rapidCooldownMs)
        assertEquals(5L, defaults.rapidGestureDurationMs)
        assertEquals(5, defaults.rapidTargetMinutes)
        assertEquals(30_000L, defaults.rapidLockoutCooldownMs)
        assertFalse(defaults.rapidEnableOptionalFilters)
    }

    @Test
    fun `pre-trigger detects DRIVER TU TAXI BGA with SERVICIO DISPONIBLE`() {
        assertTrue(
            RapidFireEngine.isPreTriggerNotification(
                listOf("DRIVER TU TAXI BGA", "SERVICIO DISPONIBLE")
            )
        )
        assertTrue(
            RapidFireEngine.isPreTriggerNotification(
                listOf("driver tu taxi bga - nuevo servicio disponible ahora")
            )
        )
        assertFalse(
            RapidFireEngine.isPreTriggerNotification(
                listOf("DRIVER TU TAXI BGA", "Viaje finalizado")
            )
        )
        assertFalse(
            RapidFireEngine.isPreTriggerNotification(emptyList())
        )
    }

    @Test
    fun `matchesMinuteLabel strictly matches configured 3 5 or 7 minute buttons`() {
        assertTrue(RapidFireEngine.matchesMinuteLabel("5", null, 5))
        assertTrue(RapidFireEngine.matchesMinuteLabel(" 5 min ", null, 5))
        assertTrue(RapidFireEngine.matchesMinuteLabel("5m", null, 5))
        assertTrue(RapidFireEngine.matchesMinuteLabel(null, "5 min.", 5))
        assertTrue(RapidFireEngine.matchesMinuteLabel("3 minutos", null, 3))
        assertTrue(RapidFireEngine.matchesMinuteLabel("7", null, 7))

        assertFalse(RapidFireEngine.matchesMinuteLabel("Calle 5 # 23-45", null, 5))
        assertFalse(RapidFireEngine.matchesMinuteLabel("35", null, 5))
        assertFalse(RapidFireEngine.matchesMinuteLabel("3", null, 5))
    }

    @Test
    fun `lockout and target minute normalization enforce 30s guard and allowed buttons`() {
        assertFalse(RapidFireEngine.isLockoutActive(nowMs = 10_000L, lockoutUntilMs = 0L))
        assertTrue(RapidFireEngine.isLockoutActive(nowMs = 20_000L, lockoutUntilMs = 40_000L))
        assertFalse(RapidFireEngine.isLockoutActive(nowMs = 40_000L, lockoutUntilMs = 40_000L))

        assertEquals(3, BotConfig.normalizeTargetMinutes(3))
        assertEquals(5, BotConfig.normalizeTargetMinutes(5))
        assertEquals(7, BotConfig.normalizeTargetMinutes(7))
        assertEquals(5, BotConfig.normalizeTargetMinutes(10))
    }

    @Test
    fun `optional filters are bypassed by default and evaluated only when enabled`() {
        val farOfferTexts = listOf("3.5 km recogida", "2.0 km viaje", "$3.000")
        val fastDefaults = BotSettings(
            activeProfile = BotProfile.RAPID_FIRE,
            rapidEnableOptionalFilters = false,
            maxPickupMeters = 500
        )
        assertTrue(RapidFireEngine.passesOptionalFilters(farOfferTexts, fastDefaults))

        val filteredSettings = fastDefaults.copy(rapidEnableOptionalFilters = true)
        assertFalse(RapidFireEngine.passesOptionalFilters(farOfferTexts, filteredSettings))
    }
}
