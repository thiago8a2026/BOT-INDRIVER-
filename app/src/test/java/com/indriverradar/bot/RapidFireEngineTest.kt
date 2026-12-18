package com.indriverradar.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RapidFireEngineTest {

    @Test
    fun `target package and driver context match configured package or DRIVER TU TAXI BGA flow`() {
        assertFalse(RapidFireEngine.isTargetPackageMatch("", "com.app.servicios", "com.app.servicios"))
        assertTrue(RapidFireEngine.isTargetPackageMatch(" com.app.servicios ", "com.app.servicios", null))
        assertTrue(RapidFireEngine.isTargetPackageMatch("com.app.servicios", null, "com.app.servicios"))

        assertTrue(
            RapidFireEngine.isDriverFlowContext(
                configuredPackage = "",
                eventPackage = "com.tutaxibga.driver",
                rootPackage = "com.tutaxibga.driver",
                texts = listOf("DRIVER TU TAXI BGA", "Servicios Disponibles")
            )
        )
        assertTrue(
            RapidFireEngine.isDriverFlowContext(
                configuredPackage = "",
                eventPackage = "com.tutaxibga.driver",
                rootPackage = "com.tutaxibga.driver",
                texts = listOf("Confirmar Servicio", "PRUEBAS PORVENIR", "RECHAZAR SERVICIO")
            )
        )
        assertFalse(
            RapidFireEngine.isDriverFlowContext(
                configuredPackage = "com.tutaxibga.driver",
                eventPackage = "com.whatsapp",
                rootPackage = "com.whatsapp",
                texts = listOf("Confirmar Servicio")
            )
        )
    }

    @Test
    fun `forbidden buttons 3 5 7 and RECHAZAR SERVICIO are never auto-clicked`() {
        val keywords = RapidFireEngine.parseTriggerKeywords("SERVICIO DISPONIBLE,NUEVO SERVICIO,3,5,7,RECHAZAR SERVICIO")

        assertTrue(RapidFireEngine.isForbiddenAutoTapNode("3", null))
        assertTrue(RapidFireEngine.isForbiddenAutoTapNode("5", null))
        assertTrue(RapidFireEngine.isForbiddenAutoTapNode("7", null))
        assertTrue(RapidFireEngine.isForbiddenAutoTapNode("5 min", null))
        assertTrue(RapidFireEngine.isForbiddenAutoTapNode("RECHAZAR SERVICIO", null))
        assertTrue(RapidFireEngine.isForbiddenAutoTapNode(null, "Rechazar"))

        assertFalse(RapidFireEngine.matchesNodeCriteria("3", null, null, "", keywords))
        assertFalse(RapidFireEngine.matchesNodeCriteria("5", null, null, "", keywords))
        assertFalse(RapidFireEngine.matchesNodeCriteria("7", null, null, "", keywords))
        assertFalse(RapidFireEngine.matchesNodeCriteria("RECHAZAR SERVICIO", null, null, "", keywords))
        assertTrue(RapidFireEngine.matchesNodeCriteria("SERVICIO DISPONIBLE", null, null, "", keywords))
    }

    @Test
    fun `detects Confirmar Servicio, active ride, and 30-second ban or rejection triggers`() {
        assertTrue(RapidFireEngine.isConfirmServiceText("Confirmar Servicio"))
        assertTrue(RapidFireEngine.isConfirmServiceText("RECHAZAR SERVICIO"))
        assertTrue(RapidFireEngine.isPostCaptureText("Confirmar Servicio"))
        assertTrue(RapidFireEngine.isPostCaptureText("Recoger al Cliente"))
        assertTrue(RapidFireEngine.isPostCaptureText("Servicio asignado"))
        assertFalse(RapidFireEngine.isPostCaptureText("SERVICIO DISPONIBLE"))

        assertTrue(RapidFireEngine.isLockoutTriggerText("QUEDAS BANEADO POR 30 SEGUNDOS"))
        assertTrue(RapidFireEngine.isLockoutTriggerText("NO DISPONIBLE"))
        assertTrue(RapidFireEngine.isLockoutTriggerText("Servicio rechazado"))
        assertTrue(RapidFireEngine.isRejectActionText("RECHAZAR SERVICIO"))
        assertFalse(RapidFireEngine.isLockoutTriggerText("SERVICIO DISPONIBLE"))
    }

    @Test
    fun `top service alert detects SERVICIO DISPONIBLE and ignores Confirmar Servicio or 30s ban`() {
        val keywords = RapidFireEngine.parseTriggerKeywords("SERVICIO DISPONIBLE,NUEVO SERVICIO,DRIVER TU TAXI BGA")

        assertTrue(
            RapidFireEngine.isTopServiceAlert(
                texts = listOf("DRIVER TU TAXI BGA", "SERVICIO DISPONIBLE", "PRUEBAS PORVENIR"),
                eventPackage = "com.android.systemui",
                configuredTargetPackage = "",
                keywords = keywords
            )
        )
        assertFalse(
            RapidFireEngine.isTopServiceAlert(
                texts = listOf("Confirmar Servicio", "PRUEBAS PORVENIR", "3", "5", "7", "RECHAZAR SERVICIO"),
                eventPackage = "com.tutaxibga.driver",
                configuredTargetPackage = "",
                keywords = keywords
            )
        )
        assertFalse(
            RapidFireEngine.isTopServiceAlert(
                texts = listOf("DRIVER TU TAXI BGA", "QUEDAS BANEADO POR 30 SEGUNDOS"),
                eventPackage = "com.tutaxibga.driver",
                configuredTargetPackage = "",
                keywords = keywords
            )
        )
        assertTrue(RapidFireEngine.containsUnavailableState(listOf("Aviso", "QUEDAS BANEADO POR 30 SEGUNDOS")))
    }

    @Test
    fun `lockout defaults to 30 seconds and enforces cooldown window`() {
        val defaults = BotSettings()
        assertEquals(30_000L, defaults.rapidLockoutCooldownMs)
        assertEquals(30_000L, BotConfig.DEFAULT_RAPID_LOCKOUT_MS)

        assertFalse(RapidFireEngine.isLockoutActive(nowMs = 10_000L, lockoutUntilMs = 0L))
        assertTrue(RapidFireEngine.isLockoutActive(nowMs = 15_000L, lockoutUntilMs = 40_000L))
        assertFalse(RapidFireEngine.isLockoutActive(nowMs = 40_000L, lockoutUntilMs = 40_000L))
    }

    @Test
    fun `notification listener matches SERVICIO DISPONIBLE and Confirmar Servicio while ignoring bans and ongoing ride notifications`() {
        val keywords = RapidFireEngine.parseTriggerKeywords("SERVICIO DISPONIBLE,NUEVO SERVICIO,DRIVER TU TAXI BGA")

        assertTrue(
            RapidFireEngine.isIncomingNotificationServiceAlert(
                texts = listOf("DRIVER TU TAXI BGA", "SERVICIO DISPONIBLE • PRUEBAS PORVENIR"),
                notificationPackage = "com.tutaxibga.driver",
                appLabel = "DRIVER TU TAXI BGA",
                configuredTargetPackage = "",
                keywords = keywords
            )
        )
        assertTrue(
            RapidFireEngine.isIncomingNotificationServiceAlert(
                texts = listOf("Confirmar Servicio", "Tienes un servicio nuevo"),
                notificationPackage = "com.tutaxibga.driver",
                appLabel = "DRIVER TU TAXI BGA",
                configuredTargetPackage = "",
                keywords = keywords
            )
        )
        assertFalse(
            RapidFireEngine.isIncomingNotificationServiceAlert(
                texts = listOf("QUEDAS BANEADO POR 30 SEGUNDOS", "NO DISPONIBLE"),
                notificationPackage = "com.tutaxibga.driver",
                appLabel = "DRIVER TU TAXI BGA",
                configuredTargetPackage = "",
                keywords = keywords
            )
        )
        assertFalse(
            RapidFireEngine.isIncomingNotificationServiceAlert(
                texts = listOf("En camino", "Recoger al Cliente"),
                notificationPackage = "com.tutaxibga.driver",
                appLabel = "DRIVER TU TAXI BGA",
                configuredTargetPackage = "",
                keywords = keywords
            )
        )
    }
}
