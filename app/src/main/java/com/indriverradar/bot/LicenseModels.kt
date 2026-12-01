package com.indriverradar.bot

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.IgnoreExtraProperties
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object LicenseConstants {
    /**
     * ÚNICO MÁXIMO ADMINISTRADOR:
     * Cambia este correo aquí (y en firestore.rules + index.html) si necesitas transferir
     * el superpoder de administrador a otra cuenta Google.
     */
    const val ADMIN_EMAIL = "cm2026enero@gmail.com"

    const val COLLECTION_LICENSES = "licenses"
    const val COLLECTION_USERS = "users"
    const val CODE_REGEX_PATTERN = "^[A-Z0-9-]{8,32}$"
}

enum class LicenseDuration(val storageKey: String, val labelEs: String) {
    SEVEN_DAYS("7d", "7 días"),
    ONE_MONTH("1m", "1 mes"),
    THREE_MONTHS("3m", "3 meses"),
    ONE_YEAR("1y", "1 año"),
    FOREVER("forever", "Para siempre");

    companion object {
        fun fromStorage(raw: String?): LicenseDuration {
            return entries.firstOrNull { it.storageKey.equals(raw?.trim(), ignoreCase = true) }
                ?: SEVEN_DAYS
        }
    }
}

enum class LicenseStatus(val storageKey: String) {
    ACTIVE("active"),
    PAUSED("paused"),
    REVOKED("revoked");

    companion object {
        fun fromStorage(raw: String?): LicenseStatus {
            return entries.firstOrNull { it.storageKey.equals(raw?.trim(), ignoreCase = true) }
                ?: REVOKED
        }
    }
}

enum class EffectiveLicenseState {
    ADMIN_BYPASS,
    VALID,
    UNAUTHENTICATED,
    NO_LICENSE,
    NOT_FOUND,
    PAUSED,
    REVOKED,
    EXPIRED,
    WRONG_ACCOUNT,
    WRONG_DEVICE,
    ERROR,
}

@Keep
@IgnoreExtraProperties
data class LicenseRecord(
    val code: String = "",
    val durationType: String = LicenseDuration.SEVEN_DAYS.storageKey,
    val durationLabel: String = LicenseDuration.SEVEN_DAYS.labelEs,
    val status: String = LicenseStatus.ACTIVE.storageKey,
    val createdByEmail: String = LicenseConstants.ADMIN_EMAIL,
    val createdAt: Timestamp? = null,
    val updatedAt: Timestamp? = null,
    val activatedAt: Timestamp? = null,
    val expiresAt: Timestamp? = null,
    val boundUserId: String? = null,
    val boundEmail: String? = null,
    val boundDeviceId: String? = null,
    val note: String? = null,
) {
    fun durationEnum(): LicenseDuration = LicenseDuration.fromStorage(durationType)
    fun statusEnum(): LicenseStatus = LicenseStatus.fromStorage(status)
    fun expiresAtMillis(): Long? = expiresAt?.toDate()?.time
    fun activatedAtMillis(): Long? = activatedAt?.toDate()?.time
}

@Keep
@IgnoreExtraProperties
data class UserLicenseProfile(
    val uid: String = "",
    val email: String? = null,
    val displayName: String? = null,
    val activeLicenseCode: String? = null,
    val deviceId: String? = null,
    val updatedAt: Timestamp? = null,
)

data class LicenseEvaluationResult(
    val authorized: Boolean,
    val state: EffectiveLicenseState,
    val message: String,
    val expiresAtMillis: Long? = null,
    val record: LicenseRecord? = null,
)

object LicenseValidator {

    private val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val CODE_REGEX = Regex(LicenseConstants.CODE_REGEX_PATTERN)
    private val secureRandom = SecureRandom()

    fun normalizeCode(raw: String): String {
        return raw.trim()
            .uppercase(Locale.US)
            .replace(" ", "")
    }

    fun isValidCodeFormat(normalizedCode: String): Boolean {
        return CODE_REGEX.matches(normalizedCode)
    }

    fun isAdminEmail(email: String?, emailVerified: Boolean): Boolean {
        if (!emailVerified || email.isNullOrBlank()) return false
        return email.trim().equals(LicenseConstants.ADMIN_EMAIL, ignoreCase = true)
    }

    fun generateRandomCode(prefix: String = "ANT"): String {
        fun randomSegment(length: Int): String = buildString(length) {
            repeat(length) {
                append(CODE_ALPHABET[secureRandom.nextInt(CODE_ALPHABET.length)])
            }
        }
        return "${prefix.uppercase(Locale.US)}-${randomSegment(4)}-${randomSegment(4)}"
    }

    fun computeExpiryMillis(duration: LicenseDuration, baseMillis: Long): Long? {
        return when (duration) {
            LicenseDuration.SEVEN_DAYS -> {
                val cal = Calendar.getInstance().apply {
                    timeInMillis = baseMillis
                    add(Calendar.DAY_OF_YEAR, 7)
                }
                cal.timeInMillis
            }
            LicenseDuration.ONE_MONTH -> {
                val cal = Calendar.getInstance().apply {
                    timeInMillis = baseMillis
                    add(Calendar.MONTH, 1)
                }
                cal.timeInMillis
            }
            LicenseDuration.THREE_MONTHS -> {
                val cal = Calendar.getInstance().apply {
                    timeInMillis = baseMillis
                    add(Calendar.MONTH, 3)
                }
                cal.timeInMillis
            }
            LicenseDuration.ONE_YEAR -> {
                val cal = Calendar.getInstance().apply {
                    timeInMillis = baseMillis
                    add(Calendar.YEAR, 1)
                }
                cal.timeInMillis
            }
            LicenseDuration.FOREVER -> null
        }
    }

    fun extendExpiryMillis(
        currentExpiryMillis: Long?,
        extraDuration: LicenseDuration,
        nowMillis: Long,
    ): Long? {
        if (extraDuration == LicenseDuration.FOREVER) return null
        val anchor = maxOf(nowMillis, currentExpiryMillis ?: nowMillis)
        return computeExpiryMillis(extraDuration, anchor)
    }

    fun evaluateCodeForUser(
        record: LicenseRecord?,
        userId: String?,
        deviceId: String,
        nowMillis: Long,
    ): LicenseEvaluationResult {
        if (userId.isNullOrBlank()) {
            return LicenseEvaluationResult(
                authorized = false,
                state = EffectiveLicenseState.UNAUTHENTICATED,
                message = "Inicia sesión con Google para validar tu licencia."
            )
        }
        if (record == null || record.code.isBlank()) {
            return LicenseEvaluationResult(
                authorized = false,
                state = EffectiveLicenseState.NOT_FOUND,
                message = "El código ingresado no existe o no fue encontrado."
            )
        }

        when (record.statusEnum()) {
            LicenseStatus.PAUSED -> {
                return LicenseEvaluationResult(
                    authorized = false,
                    state = EffectiveLicenseState.PAUSED,
                    message = "Licencia PAUSADA temporalmente por el administrador.",
                    record = record
                )
            }
            LicenseStatus.REVOKED -> {
                return LicenseEvaluationResult(
                    authorized = false,
                    state = EffectiveLicenseState.REVOKED,
                    message = "Licencia REVOCADA por el administrador.",
                    record = record
                )
            }
            LicenseStatus.ACTIVE -> Unit
        }

        val boundUid = record.boundUserId?.takeIf { it.isNotBlank() }
        if (boundUid != null && boundUid != userId) {
            return LicenseEvaluationResult(
                authorized = false,
                state = EffectiveLicenseState.WRONG_ACCOUNT,
                message = "Este código ya está vinculado a otra cuenta de Google.",
                record = record
            )
        }

        val boundDevice = record.boundDeviceId?.takeIf { it.isNotBlank() }
        if (boundDevice != null && boundDevice != deviceId) {
            return LicenseEvaluationResult(
                authorized = false,
                state = EffectiveLicenseState.WRONG_DEVICE,
                message = "Este código ya fue activado en otro dispositivo Android.",
                record = record
            )
        }

        val duration = record.durationEnum()
        val expiryMillis = record.expiresAtMillis()
        if (duration != LicenseDuration.FOREVER && expiryMillis != null && nowMillis >= expiryMillis) {
            return LicenseEvaluationResult(
                authorized = false,
                state = EffectiveLicenseState.EXPIRED,
                message = "Tu licencia (${duration.labelEs}) venció el ${formatDateShort(expiryMillis)}.",
                expiresAtMillis = expiryMillis,
                record = record
            )
        }

        val detail = if (duration == LicenseDuration.FOREVER || expiryMillis == null) {
            "Licencia activa • Vitalicia (Para siempre)"
        } else {
            "Licencia activa (${duration.labelEs}) • Vence: ${formatDateShort(expiryMillis)}"
        }

        return LicenseEvaluationResult(
            authorized = true,
            state = EffectiveLicenseState.VALID,
            message = detail,
            expiresAtMillis = if (duration == LicenseDuration.FOREVER) null else expiryMillis,
            record = record
        )
    }

    fun deriveAdminDisplayStatus(record: LicenseRecord, nowMillis: Long): String {
        return when (record.statusEnum()) {
            LicenseStatus.REVOKED -> "Revocado"
            LicenseStatus.PAUSED -> "Pausado"
            LicenseStatus.ACTIVE -> {
                val duration = record.durationEnum()
                val expiry = record.expiresAtMillis()
                when {
                    duration != LicenseDuration.FOREVER && expiry != null && nowMillis >= expiry -> "Vencido"
                    !record.boundUserId.isNullOrBlank() -> "Usado (Activo)"
                    else -> "Activo (Disponible)"
                }
            }
        }
    }

    fun formatDateShort(millis: Long?): String {
        if (millis == null) return "Sin vencimiento"
        val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
        return fmt.format(Date(millis))
    }
}
