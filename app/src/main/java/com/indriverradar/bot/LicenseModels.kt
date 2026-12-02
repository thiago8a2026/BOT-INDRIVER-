package com.indriverradar.bot

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.IgnoreExtraProperties
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

object LicenseConstants {
    const val COLLECTION_TOKENS = "tokens"
    const val CODE_REGEX_PATTERN = "^[A-Z0-9-]{6,32}$"
}

enum class TokenStatus(val storageKey: String) {
    ACTIVE("activo"),
    EXPIRED("expirado"),
    BLOCKED("bloqueado");

    companion object {
        fun fromStorage(raw: String?): TokenStatus {
            return when (raw?.trim()?.lowercase(Locale.US)) {
                "activo", "active" -> ACTIVE
                "expirado", "expired" -> EXPIRED
                else -> BLOCKED
            }
        }
    }
}

enum class EffectiveLicenseState {
    VALID,
    NO_LICENSE,
    NOT_FOUND,
    BLOCKED,
    EXPIRED,
    WRONG_DEVICE,
    ERROR,
}

@Keep
@IgnoreExtraProperties
data class AccessTokenRecord(
    val codigo: String = "",
    val diasDuracion: Long = 0L,
    val fechaCreacion: Timestamp? = null,
    val fechaExpiracion: Timestamp? = null,
    val estado: String = TokenStatus.BLOCKED.storageKey,
    val deviceId: String? = null,
) {
    fun statusEnum(): TokenStatus = TokenStatus.fromStorage(estado)
    fun expiresAtMillis(): Long? = fechaExpiracion?.toDate()?.time
}

data class LicenseEvaluationResult(
    val authorized: Boolean,
    val state: EffectiveLicenseState,
    val message: String,
    val expiresAtMillis: Long? = null,
    val record: AccessTokenRecord? = null,
)

object TokenValidator {

    private val CODE_REGEX = Regex(LicenseConstants.CODE_REGEX_PATTERN)

    fun normalizeCode(raw: String): String {
        return raw.trim()
            .uppercase(Locale.US)
            .replace(" ", "")
    }

    fun isValidCodeFormat(normalizedCode: String): Boolean {
        return CODE_REGEX.matches(normalizedCode)
    }

    fun evaluateToken(
        record: AccessTokenRecord?,
        deviceId: String,
        nowMillis: Long,
    ): LicenseEvaluationResult {
        if (record == null || record.codigo.isBlank()) {
            return LicenseEvaluationResult(
                authorized = false,
                state = EffectiveLicenseState.NOT_FOUND,
                message = "El código de acceso no existe."
            )
        }

        when (record.statusEnum()) {
            TokenStatus.BLOCKED -> {
                return LicenseEvaluationResult(
                    authorized = false,
                    state = EffectiveLicenseState.BLOCKED,
                    message = "Código BLOQUEADO por el administrador.",
                    record = record
                )
            }
            TokenStatus.EXPIRED -> {
                return LicenseEvaluationResult(
                    authorized = false,
                    state = EffectiveLicenseState.EXPIRED,
                    message = "Este código de acceso ha expirado.",
                    expiresAtMillis = record.expiresAtMillis(),
                    record = record
                )
            }
            TokenStatus.ACTIVE -> Unit
        }

        val expiryMillis = record.expiresAtMillis()
        if (expiryMillis == null || nowMillis >= expiryMillis) {
            return LicenseEvaluationResult(
                authorized = false,
                state = EffectiveLicenseState.EXPIRED,
                message = if (expiryMillis != null) {
                    "Tu código expiró el ${formatDateShort(expiryMillis)}."
                } else {
                    "El código no tiene fecha de expiración válida."
                },
                expiresAtMillis = expiryMillis,
                record = record
            )
        }

        val boundDevice = record.deviceId?.trim()?.takeIf { it.isNotEmpty() }
        if (boundDevice != null && boundDevice != deviceId) {
            return LicenseEvaluationResult(
                authorized = false,
                state = EffectiveLicenseState.WRONG_DEVICE,
                message = "Código en uso en otro dispositivo",
                expiresAtMillis = expiryMillis,
                record = record
            )
        }

        val remainingDays = ceil((expiryMillis - nowMillis).toDouble() / 86_400_000.0).toLong().coerceAtLeast(1L)
        return LicenseEvaluationResult(
            authorized = true,
            state = EffectiveLicenseState.VALID,
            message = "Token activo (${record.codigo}) • Restan $remainingDays día(s) • Vence: ${formatDateShort(expiryMillis)}",
            expiresAtMillis = expiryMillis,
            record = record
        )
    }

    fun formatDateShort(millis: Long?): String {
        if (millis == null) return "Sin fecha"
        val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
        return fmt.format(Date(millis))
    }
}
