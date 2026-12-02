package com.indriverradar.bot

import com.google.firebase.Timestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class LicenseValidatorTest {

    @Test
    fun `token activo dentro de vigencia autoriza con deviceId null o coincidente`() {
        val now = 1_760_000_000_000L
        val futureExp = Timestamp(Date(now + 7 * 86_400_000L))

        val unclaimed = AccessTokenRecord(
            codigo = "ANTHI-8492",
            diasDuracion = 7L,
            fechaCreacion = Timestamp(Date(now - 5_000L)),
            fechaExpiracion = futureExp,
            estado = "activo",
            deviceId = null,
        )
        val okUnclaimed = TokenValidator.evaluateToken(unclaimed, "android_dev_1", now)
        assertTrue(okUnclaimed.authorized)
        assertEquals(EffectiveLicenseState.VALID, okUnclaimed.state)

        val claimedSameDevice = unclaimed.copy(deviceId = "android_dev_1")
        val okSame = TokenValidator.evaluateToken(claimedSameDevice, "android_dev_1", now)
        assertTrue(okSame.authorized)
        assertEquals(EffectiveLicenseState.VALID, okSame.state)
    }

    @Test
    fun `token usado en otro dispositivo rechaza acceso con mensaje exacto`() {
        val now = 1_760_000_000_000L
        val record = AccessTokenRecord(
            codigo = "ANTHI-8492",
            diasDuracion = 15L,
            fechaCreacion = Timestamp(Date(now - 5_000L)),
            fechaExpiracion = Timestamp(Date(now + 86_400_000L)),
            estado = "activo",
            deviceId = "android_dev_1",
        )

        val wrongDevice = TokenValidator.evaluateToken(record, "android_dev_2", now)
        assertFalse(wrongDevice.authorized)
        assertEquals(EffectiveLicenseState.WRONG_DEVICE, wrongDevice.state)
        assertEquals("Código en uso en otro dispositivo", wrongDevice.message)
    }

    @Test
    fun `token bloqueado o expirado por fecha o estado rechaza acceso`() {
        val now = 1_760_000_000_000L
        val base = AccessTokenRecord(
            codigo = "ANTHI-8492",
            diasDuracion = 30L,
            fechaCreacion = Timestamp(Date(now - 100_000L)),
            fechaExpiracion = Timestamp(Date(now + 86_400_000L)),
            estado = "activo",
            deviceId = "android_dev_1",
        )

        val blocked = TokenValidator.evaluateToken(base.copy(estado = "bloqueado"), "android_dev_1", now)
        assertFalse(blocked.authorized)
        assertEquals(EffectiveLicenseState.BLOCKED, blocked.state)

        val expiredStatus = TokenValidator.evaluateToken(base.copy(estado = "expirado"), "android_dev_1", now)
        assertFalse(expiredStatus.authorized)
        assertEquals(EffectiveLicenseState.EXPIRED, expiredStatus.state)

        val expiredTime = TokenValidator.evaluateToken(
            base.copy(fechaExpiracion = Timestamp(Date(now - 1_000L))),
            "android_dev_1",
            now
        )
        assertFalse(expiredTime.authorized)
        assertEquals(EffectiveLicenseState.EXPIRED, expiredTime.state)
    }
}
