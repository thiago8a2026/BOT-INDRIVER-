package com.indriverradar.bot

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import com.google.android.gms.tasks.Task
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class LicenseRepository(context: Context) {

    private val appContext = context.applicationContext
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance(
        appContext.getString(R.string.firestore_database_id)
    )
    private val prefs = appContext.getSharedPreferences(TOKEN_PREFS, Context.MODE_PRIVATE)

    @SuppressLint("HardwareIds")
    fun getDeviceId(): String {
        val androidId = runCatching {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.trim()

        if (!androidId.isNullOrBlank() && androidId != "9774d56d682e549c" && androidId.length >= 4) {
            return androidId
        }

        val fallback = prefs.getString(KEY_FALLBACK_DEVICE_ID, null)
        if (!fallback.isNullOrBlank()) return fallback
        val generated = "dev_" + UUID.randomUUID().toString().replace("-", "").take(16)
        prefs.edit().putString(KEY_FALLBACK_DEVICE_ID, generated).apply()
        return generated
    }

    fun getSavedTokenCode(): String? {
        val saved = prefs.getString(KEY_SAVED_TOKEN_CODE, null)?.trim()
        return saved?.takeIf { it.isNotEmpty() }
    }

    fun saveTokenCode(codigo: String) {
        val normalized = TokenValidator.normalizeCode(codigo)
        prefs.edit().putString(KEY_SAVED_TOKEN_CODE, normalized).apply()
        sharedSavedTokenFlow.value = normalized
    }

    fun clearSavedTokenCode() {
        prefs.edit().remove(KEY_SAVED_TOKEN_CODE).apply()
        sharedSavedTokenFlow.value = null
    }

    fun observeSavedTokenCode(): Flow<String?> {
        if (sharedSavedTokenFlow.value == null) {
            val persisted = getSavedTokenCode()
            if (persisted != null) {
                sharedSavedTokenFlow.value = persisted
            }
        }
        return savedTokenFlow
    }

    fun observeToken(codigo: String): Flow<AccessTokenRecord?> = callbackFlow {
        val normalized = TokenValidator.normalizeCode(codigo)
        val path = "${LicenseConstants.COLLECTION_TOKENS}/$normalized"
        val registration = db.document(path).addSnapshotListener { snapshot, error ->
            if (error != null) {
                handleFirestoreError(error, OperationType.GET, path)
                close(error)
                return@addSnapshotListener
            }
            if (snapshot == null || !snapshot.exists()) {
                trySend(null)
                return@addSnapshotListener
            }
            val record = snapshot.toObject(
                AccessTokenRecord::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            )
            trySend(record)
        }
        awaitClose { registration.remove() }
    }.catch { error ->
        val fsError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (error is CancellationException && fsError == null) throw error
        throw error
    }

    suspend fun activateToken(rawCode: String): Result<AccessTokenRecord> {
        val normalizedCode = TokenValidator.normalizeCode(rawCode)
        if (!TokenValidator.isValidCodeFormat(normalizedCode)) {
            return Result.failure(
                IllegalArgumentException("Formato de código inválido. Ejemplo: ANTHI-8492")
            )
        }

        val currentDeviceId = getDeviceId()
        val tokenPath = "${LicenseConstants.COLLECTION_TOKENS}/$normalizedCode"

        return try {
            val snapshot = db.document(tokenPath).get(Source.SERVER).awaitTask()
            if (!snapshot.exists()) {
                return Result.failure(IllegalStateException("El código $normalizedCode no existe."))
            }

            val record = snapshot.toObject(
                AccessTokenRecord::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            ) ?: return Result.failure(IllegalStateException("No se pudo leer el token."))

            val evaluation = TokenValidator.evaluateToken(
                record = record,
                deviceId = currentDeviceId,
                nowMillis = System.currentTimeMillis()
            )
            if (!evaluation.authorized) {
                return Result.failure(IllegalStateException(evaluation.message))
            }

            val finalRecord = if (record.deviceId.isNullOrBlank()) {
                db.document(tokenPath).update("deviceId", currentDeviceId).awaitTask()
                record.copy(deviceId = currentDeviceId)
            } else {
                record
            }

            saveTokenCode(normalizedCode)
            Result.success(finalRecord)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, tokenPath)
            Result.failure(e)
        }
    }

    suspend fun validateSavedTokenAgainstServer(): LicenseEvaluationResult {
        val savedCode = getSavedTokenCode()
            ?: return LicenseEvaluationResult(
                authorized = false,
                state = EffectiveLicenseState.NO_LICENSE,
                message = "Ingresa tu código de acceso para activar la app."
            )

        val tokenPath = "${LicenseConstants.COLLECTION_TOKENS}/$savedCode"
        return try {
            val snapshot = db.document(tokenPath).get(Source.SERVER).awaitTask()
            if (!snapshot.exists()) {
                return LicenseEvaluationResult(
                    authorized = false,
                    state = EffectiveLicenseState.NOT_FOUND,
                    message = "El código $savedCode ya no existe."
                )
            }

            val record = snapshot.toObject(
                AccessTokenRecord::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            ) ?: return LicenseEvaluationResult(
                authorized = false,
                state = EffectiveLicenseState.ERROR,
                message = "No se pudo leer el token en Firebase."
            )

            val evaluation = TokenValidator.evaluateToken(
                record = record,
                deviceId = getDeviceId(),
                nowMillis = System.currentTimeMillis()
            )
            if (evaluation.authorized && record.deviceId.isNullOrBlank()) {
                db.document(tokenPath).update("deviceId", getDeviceId()).awaitTask()
                evaluation.copy(record = record.copy(deviceId = getDeviceId()))
            } else {
                evaluation
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, tokenPath)
            LicenseEvaluationResult(
                authorized = false,
                state = EffectiveLicenseState.ERROR,
                message = "No se pudo validar el código en Firebase: ${e.localizedMessage ?: "sin conexión"}"
            )
        }
    }

    companion object {
        private const val TOKEN_PREFS = "anthi_token_prefs"
        private const val KEY_SAVED_TOKEN_CODE = "active_token_code_v1"
        private const val KEY_FALLBACK_DEVICE_ID = "fallback_device_id_v1"

        private val sharedSavedTokenFlow = MutableStateFlow<String?>(null)
        val savedTokenFlow: StateFlow<String?> = sharedSavedTokenFlow.asStateFlow()
    }
}

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { exception ->
        if (cont.isActive) cont.resumeWithException(exception)
    }
    addOnCanceledListener {
        cont.cancel()
    }
}
