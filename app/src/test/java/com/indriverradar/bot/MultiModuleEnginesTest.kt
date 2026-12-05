package com.indriverradar.bot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiModuleEnginesTest {

    @Test
    fun `movil filtra modalidades de pago M39 porteria y recogida maxima`() {
        val config = MovilModuleConfig(
            maxPickupKm = 1.5,
            allowCash = true,
            allowCard = false,
            allowNequi = true,
            allowDaviplata = false,
            allowPlataformaAzul = false,
            requireM39Porteria = false,
            arrivalMinutes = 4
        )

        val okNequi = MovilEngine.evaluateService(
            texts = listOf("Recogida 900 m", "Pago: Nequi", "Aceptar"),
            config = config
        )
        assertTrue(okNequi.shouldAccept)
        assertTrue(MovilPaymentModality.NEQUI in okNequi.detectedModalities)
        assertEquals(0.9, okNequi.detectedPickupKm ?: 0.0, 0.01)

        val blockedCard = MovilEngine.evaluateService(
            texts = listOf("Recogida 1.1 km", "Tarjeta de crédito", "Aceptar"),
            config = config
        )
        assertFalse(blockedCard.shouldAccept)
        assertTrue(blockedCard.reason.startsWith("SKIP_MODALIDAD"))

        val blockedPickup = MovilEngine.evaluateService(
            texts = listOf("2.2 km", "Efectivo", "Aceptar"),
            config = config
        )
        assertFalse(blockedPickup.shouldAccept)
        assertTrue(blockedPickup.reason.startsWith("SKIP_PICKUP"))

        val requireM39 = config.copy(requireM39Porteria = true)
        val withoutM39 = MovilEngine.evaluateService(
            texts = listOf("1.0 km", "Efectivo", "Aceptar"),
            config = requireM39
        )
        assertFalse(withoutM39.shouldAccept)
        assertTrue(withoutM39.reason.startsWith("SKIP_M39"))

        val withM39 = MovilEngine.evaluateService(
            texts = listOf("1.0 km", "Efectivo", "M39 portería $1.000", "Aceptar"),
            config = requireM39
        )
        assertTrue(withM39.shouldAccept)
        assertTrue(withM39.hasM39Porteria)

        val exact1500m = MovilEngine.evaluateService(
            texts = listOf("1.500 m", "Efectivo", "Aceptar servicio"),
            config = config
        )
        assertTrue(exact1500m.shouldAccept)
        assertEquals(1.5, exact1500m.detectedPickupKm ?: 0.0, 0.01)

        val over1500m = MovilEngine.evaluateService(
            texts = listOf("1.800 m", "Efectivo", "Aceptar servicio"),
            config = config
        )
        assertFalse(over1500m.shouldAccept)
        assertTrue(over1500m.reason.startsWith("SKIP_PICKUP"))

        val allDisabled = config.copy(
            allowCash = false,
            allowCard = false,
            allowNequi = false,
            allowDaviplata = false,
            allowPlataformaAzul = false
        )
        assertFalse(MovilEngine.evaluateService(listOf("1.0 km", "Aceptar"), allDisabled).shouldAccept)
        assertTrue(MovilEngine.hasIncomingServiceContext(listOf("1.2 km", "Nequi"), config))
        assertFalse(MovilEngine.hasIncomingServiceContext(listOf("En línea", "Buscando servicios"), config))
        assertTrue(MovilEngine.isPostAcceptScreen(listOf("Servicio asignado", "En camino")))
    }

    @Test
    fun `movil selecciona tiempo de llegada permitido 2 3 4 5 6 8 sin confundir km o pesos`() {
        assertEquals(4, MovilModuleConfig().arrivalMinutes)
        assertEquals(listOf(2, 3, 4, 5, 6, 8), MovilModuleConfig.ALLOWED_ARRIVAL_MINUTES)
        assertTrue(MovilEngine.isArrivalTimeOptionMatch("4", null, targetMinutes = 4))
        assertTrue(MovilEngine.isArrivalTimeOptionMatch("6", null, targetMinutes = 6))
        assertTrue(MovilEngine.isArrivalTimeOptionMatch("6 min", null, targetMinutes = 6))
        assertFalse(MovilEngine.isArrivalTimeOptionMatch("4 m", null, targetMinutes = 4))
        assertFalse(MovilEngine.isArrivalTimeOptionMatch("4 km", null, targetMinutes = 4))
        assertFalse(MovilEngine.isArrivalTimeOptionMatch("$4.000", null, targetMinutes = 4))
        assertFalse(MovilEngine.isArrivalTimeOptionMatch("5 min", null, targetMinutes = 4))
        assertTrue(MovilEngine.hasTimeSelectionScreenContext(listOf("2", "3", "4", "5", "6", "8")))
    }

    @Test
    fun `movil acepta servicio de 300 m con maxPickupKm 1_5 sin bloquear por texto de minutos ni trayecto`() {
        val cashOnly = MovilModuleConfig(
            maxPickupKm = 1.5,
            allowCash = true,
            allowCard = false,
            allowNequi = false,
            allowDaviplata = false,
            allowPlataformaAzul = false,
            requireM39Porteria = false,
            arrivalMinutes = 4
        )

        val card300m = listOf(
            "Hace 2 m",
            "Trayecto: 4.5 km",
            "300 m",
            "Tiempo estimado: 2 minutos",
            "Cra 27 # 34-10 Edificio Azul",
            "Efectivo",
            "Aceptar servicio"
        )
        assertFalse(MovilEngine.hasTimeSelectionScreenContext(card300m))
        assertFalse(MovilEngine.isPostAcceptScreen(card300m))
        assertTrue(MovilEngine.hasIncomingServiceContext(card300m, cashOnly))
        val eval300m = MovilEngine.evaluateService(card300m, cashOnly)
        assertTrue(eval300m.shouldAccept)
        assertEquals(0.3, eval300m.detectedPickupKm ?: 0.0, 0.001)

        val card300MetrosSinBotonTexto = listOf(
            "Radio 5 km",
            "Recogida: 300 metros",
            "Calle Azul 12-34",
            "Efectivo"
        )
        assertTrue(MovilEngine.hasIncomingServiceContext(card300MetrosSinBotonTexto, cashOnly))
        val evalMetros = MovilEngine.evaluateService(card300MetrosSinBotonTexto, cashOnly)
        assertTrue(evalMetros.shouldAccept)
        assertEquals(0.3, evalMetros.detectedPickupKm ?: 0.0, 0.001)

        val card03Km = listOf("0.3 km", "Efectivo", "Aceptar servicio")
        val eval03Km = MovilEngine.evaluateService(card03Km, cashOnly)
        assertTrue(eval03Km.shouldAccept)
        assertEquals(0.3, eval03Km.detectedPickupKm ?: 0.0, 0.001)

        assertFalse(MovilEngine.hasIncomingServiceContext(listOf("En línea", "Radio 5 km"), cashOnly))

        assertTrue(MovilEngine.isAcceptButtonText("Voy por taxímetro", null))
        assertTrue(MovilEngine.isAcceptButtonText("Voy por vale digital", null))
        assertTrue(MovilEngine.isAcceptButtonText("Voy por tarifa dinámica", null))
        assertFalse(MovilEngine.isAcceptButtonText("No voy por este servicio", null))
        assertTrue(MovilEngine.isExcludedAcceptText("Conectarse", null))
        assertTrue(MovilEngine.isExcludedAcceptText("Cerrar", null))

        val fullDefault = MovilModuleConfig()
        val cardVoyPorVale = listOf("Recogida: 300 m", "Voy por vale digital")
        assertTrue(MovilEngine.hasIncomingServiceContext(cardVoyPorVale, fullDefault))
        assertTrue(MovilEngine.evaluateService(cardVoyPorVale, fullDefault).shouldAccept)

        val card123Km = listOf("$8.000", "Distancia: 1.23 km", "Voy por taxímetro")
        val eval123 = MovilEngine.evaluateService(card123Km, fullDefault)
        assertTrue(eval123.shouldAccept)
        assertEquals(1.23, eval123.detectedPickupKm ?: 0.0, 0.001)
    }

    @Test
    fun `pemil aisla controles 3km 5km 7km y Mensaje y frena en pantalla post-captura`() {
        assertTrue(PemilEngine.isExcludedPemilControl("3 km", null, null))
        assertTrue(PemilEngine.isExcludedPemilControl("5 km", null, null))
        assertTrue(PemilEngine.isExcludedPemilControl("7 km", null, null))
        assertTrue(PemilEngine.isExcludedPemilControl("Mensaje", null, null))
        assertTrue(PemilEngine.isExcludedPemilControl("Enviar", null, "com.app:id/btn_mensaje"))
        assertTrue(PemilEngine.isExcludedPemilControl("Cancelar", null, null))
        assertFalse(PemilEngine.isExcludedPemilControl("Tomar servicio", null, "com.app:id/btn_take"))

        val keywords = RapidFireEngine.parseTriggerKeywords(PemilModuleConfig.DEFAULT_TRIGGER_TEXT)
        assertTrue(
            PemilEngine.isPemilServiceActiveInWindow(
                texts = listOf("DRIVER TU TAXI BGA", "SERVICIO DISPONIBLE", "Cra 27 # 34-12"),
                keywords = keywords
            )
        )
        assertFalse(
            PemilEngine.isPemilServiceActiveInWindow(
                texts = listOf("DRIVER TU TAXI BGA", "Confirmar Servicio", "En camino"),
                keywords = keywords
            )
        )
        assertTrue(PemilEngine.isPostCaptureScreen(listOf("Servicio asignado", "Confirmar Servicio")))
    }

    @Test
    fun `pemil usa rectangulo grande pregrabado y taxsur-sivo mantienen aislamiento`() {
        val pemilProfile = OverlayProfilePointers(
            id = BotConfig.PROFILE_PEMIL,
            name = "Pemil",
            horizontal = OverlayPointerState(enabled = false, x = 0, y = 0),
            vertical = OverlayPointerState(enabled = false, x = 0, y = 0),
            tap = OverlayPointerState(enabled = true, x = 0, y = 0),
        )
        val pemilRect = OverlayPointerConfig.resolveProfilePointerBounds(
            profile = pemilProfile,
            kind = OverlayPointerKind.TAP,
            density = 3f,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertTrue(pemilRect.width >= 700)
        assertTrue(pemilRect.height >= 600)

        val settings = BotSettings(
            activeProfileId = BotConfig.PROFILE_TAXSUR,
            rapidProfiles = mapOf(
                BotConfig.PROFILE_TAXSUR to RapidProfileConfig(targetPackage = "com.taxsur.app", tapX = 320, tapY = 1400),
                BotConfig.PROFILE_SIVO to RapidProfileConfig(targetPackage = "com.sivo.app", tapX = 720, tapY = 1650),
            )
        )
        val taxsurEffective = settings.effectiveRapidSettings(BotConfig.PROFILE_TAXSUR)
        val sivoEffective = settings.effectiveRapidSettings(BotConfig.PROFILE_SIVO)
        assertEquals("com.taxsur.app", taxsurEffective.rapidTargetPackage)
        assertEquals(320, taxsurEffective.rapidTapX)
        assertEquals("com.sivo.app", sivoEffective.rapidTargetPackage)
        assertEquals(720, sivoEffective.rapidTapX)
    }
}
