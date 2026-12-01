package com.indriverradar.bot

import com.google.firebase.Timestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class LicenseValidatorTest {

    @Test
    fun `solo admin verificado con correo exacto tiene superpoder admin`() {
        assertTrue(LicenseValidator.isAdminEmail("cm2026enero@gmail.com", emailVerified = true))
        assertTrue(LicenseValidator.isAdminEmail(" CM2026ENERO@gmail.com ", emailVerified = true))
        assertFalse(LicenseValidator.isAdminEmail("cm2026enero@gmail.com", emailVerified = false))
        assertFalse(LicenseValidator.isAdminEmail("otro@gmail.com", emailVerified = true))
        assertFalse(LicenseValidator.isAdminEmail(null, emailVerified = true))
    }

    @Test
    fun `vigencias 7d 1m 3m 1y y para siempre calculan expiracion exacta`() {
        val base = 1_760_000_000_000L

        val d7 = LicenseValidator.computeExpiryMillis(LicenseDuration.SEVEN_DAYS, base)
        val m1 = LicenseValidator.computeExpiryMillis(LicenseDuration.ONE_MONTH, base)
        val m3 = LicenseValidator.computeExpiryMillis(LicenseDuration.THREE_MONTHS, base)
        val y1 = LicenseValidator.computeExpiryMillis(LicenseDuration.ONE_YEAR, base)
        val forever = LicenseValidator.computeExpiryMillis(LicenseDuration.FOREVER, base)

        assertNotNull(d7)
        assertNotNull(m1)
        assertNotNull(m3)
        assertNotNull(y1)
        assertNull(forever)

        assertTrue(d7!! > base)
        assertTrue(m1!! > d7)
        assertTrue(m3!! > m1)
        assertTrue(y1!! > m3)
    }

    @Test
    fun `codigo activo dentro de vigencia autoriza la app y bloquea cuando vence o se revoca`() {
        val now = 1_760_000_000_000L
        val futureExp = Timestamp(Date(now + 3_600_000L))
        val pastExp = Timestamp(Date(now - 1_000L))

        val activeRecord = LicenseRecord(
            code = "ANT-7D01-TEST",
            durationType = LicenseDuration.SEVEN_DAYS.storageKey,
            durationLabel = LicenseDuration.SEVEN_DAYS.labelEs,
            status = LicenseStatus.ACTIVE.storageKey,
            boundUserId = "uid_driver_1",
            boundDeviceId = "dev_driver_1",
            expiresAt = futureExp,
        )
        val ok = LicenseValidator.evaluateCodeForUser(activeRecord, "uid_driver_1", "dev_driver_1", now)
        assertTrue(ok.authorized)
        assertEquals(EffectiveLicenseState.VALID, ok.state)

        val paused = LicenseValidator.evaluateCodeForUser(
            activeRecord.copy(status = LicenseStatus.PAUSED.storageKey),
            "uid_driver_1",
            "dev_driver_1",
            now
        )
        assertFalse(paused.authorized)
        assertEquals(EffectiveLicenseState.PAUSED, paused.state)

        val revoked = LicenseValidator.evaluateCodeForUser(
            activeRecord.copy(status = LicenseStatus.REVOKED.storageKey),
            "uid_driver_1",
            "dev_driver_1",
            now
        )
        assertFalse(revoked.authorized)
        assertEquals(EffectiveLicenseState.REVOKED, revoked.state)

        val expired = LicenseValidator.evaluateCodeForUser(
            activeRecord.copy(expiresAt = pastExp),
            "uid_driver_1",
            "dev_driver_1",
            now
        )
        assertFalse(expired.authorized)
        assertEquals(EffectiveLicenseState.EXPIRED, expired.state)

        val wrongAccount = LicenseValidator.evaluateCodeForUser(activeRecord, "uid_other", "dev_driver_1", now)
        assertFalse(wrongAccount.authorized)
        assertEquals(EffectiveLicenseState.WRONG_ACCOUNT, wrongAccount.state)

        val wrongDevice = LicenseValidator.evaluateCodeForUser(activeRecord, "uid_driver_1", "dev_other", now)
        assertFalse(wrongDevice.authorized)
        assertEquals(EffectiveLicenseState.WRONG_DEVICE, wrongDevice.state)
    }

    @Test
    fun `licencia para siempre nunca vence por tiempo pero si por revocacion o pausa`() {
        val farFutureNow = 2_500_000_000_000L
        val foreverRecord = LicenseRecord(
            code = "ANT-FORE-EVER",
            durationType = LicenseDuration.FOREVER.storageKey,
            durationLabel = LicenseDuration.FOREVER.labelEs,
            status = LicenseStatus.ACTIVE.storageKey,
            boundUserId = "uid_driver_1",
            boundDeviceId = "dev_driver_1",
            expiresAt = null,
        )

        val ok = LicenseValidator.evaluateCodeForUser(foreverRecord, "uid_driver_1", "dev_driver_1", farFutureNow)
        assertTrue(ok.authorized)
        assertNull(ok.expiresAtMillis)

        val revoked = LicenseValidator.evaluateCodeForUser(
            foreverRecord.copy(status = LicenseStatus.REVOKED.storageKey),
            "uid_driver_1",
            "dev_driver_1",
            farFutureNow
        )
        assertFalse(revoked.authorized)
        assertEquals(EffectiveLicenseState.REVOKED, revoked.state)
    }

    @Test
    fun `estados administrativos reflejan activo usado vencido pausado y revocado`() {
        val now = 1_760_000_000_000L
        val base = LicenseRecord(
            code = "ANT-STAT-TEST",
            durationType = LicenseDuration.ONE_MONTH.storageKey,
            durationLabel = LicenseDuration.ONE_MONTH.labelEs,
            status = LicenseStatus.ACTIVE.storageKey,
        )
        assertEquals("Activo (Disponible)", LicenseValidator.deriveAdminDisplayStatus(base, now))
        assertEquals(
            "Usado (Activo)",
            LicenseValidator.deriveAdminDisplayStatus(
                base.copy(boundUserId = "u1", expiresAt = Timestamp(Date(now + 1000L))),
                now
            )
        )
        assertEquals(
            "Vencido",
            LicenseValidator.deriveAdminDisplayStatus(
                base.copy(boundUserId = "u1", expiresAt = Timestamp(Date(now - 1000L))),
                now
            )
        )
        assertEquals(
            "Pausado",
            LicenseValidator.deriveAdminDisplayStatus(base.copy(status = LicenseStatus.PAUSED.storageKey), now)
        )
        assertEquals(
            "Revocado",
            LicenseValidator.deriveAdminDisplayStatus(base.copy(status = LicenseStatus.REVOKED.storageKey), now)
        )
    }
}
