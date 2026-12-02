package com.indriverradar.bot

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.gms.tasks.Task
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class LicenseRepository(context: Context) {

    private val appContext = context.applicationContext
    private val auth: FirebaseAuth = FirebaseAuth.getInstance()
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance(
        appContext.getString(R.string.firestore_database_id)
    )

    fun currentUser(): FirebaseUser? = auth.currentUser

    fun isCurrentUserAdmin(): Boolean {
        val user = auth.currentUser ?: return false
        return LicenseValidator.isAdminEmail(user.email, user.isEmailVerified)
    }

    fun getOrCreateDeviceId(): String {
        val sp = appContext.getSharedPreferences(DEVICE_PREFS, Context.MODE_PRIVATE)
        val existing = sp.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = "dev_" + UUID.randomUUID().toString().replace("-", "").take(20)
        sp.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    suspend fun attemptAutoSignIn(activity: Activity): Result<FirebaseUser?> {
        auth.currentUser?.let { return Result.success(it) }
        val webClientId = runCatching { resolveDefaultWebClientId() }.getOrNull()
            ?: return Result.success(null)
        return try {
            val credentialManager = CredentialManager.create(activity)
            val option = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(true)
                .setServerClientId(webClientId)
                .setAutoSelectEnabled(true)
                .build()
            val request = GetCredentialRequest.Builder()
                .addCredentialOption(option)
                .build()
            val result = credentialManager.getCredential(activity, request)
            val user = exchangeCredentialWithFirebase(result.credential)
            Result.success(user)
        } catch (_: NoCredentialException) {
            Result.success(null)
        } catch (_: GetCredentialCancellationException) {
            Result.success(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun signInWithGoogle(activity: Activity): Result<FirebaseUser> {
        return try {
            val webClientId = resolveDefaultWebClientId()
            val credentialManager = CredentialManager.create(activity)
            val option = GetSignInWithGoogleOption.Builder(webClientId).build()
            val request = GetCredentialRequest.Builder()
                .addCredentialOption(option)
                .build()
            val result = credentialManager.getCredential(activity, request)
            val user = exchangeCredentialWithFirebase(result.credential)
            upsertUserMetadata(user)
            Result.success(user)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    @SuppressLint("DiscouragedApi")
    private fun resolveDefaultWebClientId(): String {
        val resId = appContext.resources.getIdentifier(
            "default_web_client_id",
            "string",
            appContext.packageName,
        )
        val clientId = if (resId != 0) appContext.getString(resId).trim() else ""
        if (clientId.isBlank() || clientId.contains("placeholder", ignoreCase = true)) {
            throw IllegalStateException(
                "Falta configurar google-services.json real con OAuth Web Client (client_type 3) para iniciar sesión con Google."
            )
        }
        return clientId
    }

    private suspend fun exchangeCredentialWithFirebase(
        credential: androidx.credentials.Credential,
    ): FirebaseUser {
        if (credential is CustomCredential &&
            credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
            val googleCred = GoogleIdTokenCredential.createFrom(credential.data)
            val firebaseCred = GoogleAuthProvider.getCredential(googleCred.idToken, null)
            val authResult = auth.signInWithCredential(firebaseCred).awaitTask()
            return authResult.user
                ?: throw IllegalStateException("No se obtuvo usuario de Firebase Auth.")
        }
        throw IllegalStateException("Tipo de credencial de Google no compatible.")
    }

    suspend fun signOut(activity: Activity?) {
        withContext(NonCancellable) {
            if (activity != null) {
                runCatching {
                    CredentialManager.create(activity).clearCredentialState(ClearCredentialStateRequest())
                }
            }
            auth.signOut()
        }
    }

    fun observeAuthUser(): Flow<FirebaseUser?> = callbackFlow {
        val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
            trySend(firebaseAuth.currentUser)
        }
        auth.addAuthStateListener(listener)
        trySend(auth.currentUser)
        awaitClose { auth.removeAuthStateListener(listener) }
    }

    fun observeUserProfile(uid: String): Flow<UserLicenseProfile?> = callbackFlow {
        val path = "${LicenseConstants.COLLECTION_USERS}/$uid"
        val registration = db.document(path).addSnapshotListener { snapshot, error ->
            if (error != null) {
                handleFirestoreError(error, OperationType.GET, path)
                close(error)
                return@addSnapshotListener
            }
            val profile = snapshot?.toObject(
                UserLicenseProfile::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            )
            trySend(profile)
        }
        awaitClose { registration.remove() }
    }.catch { error ->
        val fsError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (error is CancellationException && fsError == null) throw error
        throw error
    }

    fun observeLicense(codeId: String): Flow<LicenseRecord?> = callbackFlow {
        val normalized = LicenseValidator.normalizeCode(codeId)
        val path = "${LicenseConstants.COLLECTION_LICENSES}/$normalized"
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
                LicenseRecord::class.java,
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

    fun observeAllLicensesForAdmin(): Flow<List<LicenseRecord>> = callbackFlow {
        val path = LicenseConstants.COLLECTION_LICENSES
        val registration = db.collection(path)
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    handleFirestoreError(error, OperationType.LIST, path)
                    close(error)
                    return@addSnapshotListener
                }
                val list = snapshot?.documents?.mapNotNull { doc ->
                    doc.toObject(
                        LicenseRecord::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }.orEmpty()
                trySend(list)
            }
        awaitClose { registration.remove() }
    }.catch { error ->
        val fsError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (error is CancellationException && fsError == null) throw error
        throw error
    }

    suspend fun activateLicenseCode(rawCode: String): Result<LicenseRecord> {
        val user = auth.currentUser
            ?: return Result.failure(IllegalStateException("Debes iniciar sesión con Google primero."))
        if (!user.isEmailVerified) {
            return Result.failure(IllegalStateException("Tu correo Google debe estar verificado."))
        }

        val normalizedCode = LicenseValidator.normalizeCode(rawCode)
        if (!LicenseValidator.isValidCodeFormat(normalizedCode)) {
            return Result.failure(
                IllegalArgumentException("Formato de código inválido. Verifica el código entregado por el administrador.")
            )
        }

        val deviceId = getOrCreateDeviceId()
        val licensePath = "${LicenseConstants.COLLECTION_LICENSES}/$normalizedCode"
        val userPath = "${LicenseConstants.COLLECTION_USERS}/${user.uid}"

        return try {
            val snapshot = db.document(licensePath).get().awaitTask()
            if (!snapshot.exists()) {
                return Result.failure(IllegalStateException("El código $normalizedCode no existe."))
            }

            val record = snapshot.toObject(
                LicenseRecord::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            ) ?: return Result.failure(IllegalStateException("No se pudo leer el código de licencia."))

            val now = System.currentTimeMillis()
            val evaluation = LicenseValidator.evaluateCodeForUser(
                record = record,
                userId = user.uid,
                deviceId = deviceId,
                nowMillis = now
            )
            if (!evaluation.authorized) {
                return Result.failure(IllegalStateException(evaluation.message))
            }

            val wasUnclaimed = record.boundUserId.isNullOrBlank()
            val duration = record.durationEnum()
            val computedExpiryMillis = if (wasUnclaimed) {
                LicenseValidator.computeExpiryMillis(duration, now)
            } else {
                record.expiresAtMillis()
            }

            val licenseUpdates = if (wasUnclaimed) {
                mapOf<String, Any?>(
                    "boundUserId" to user.uid,
                    "boundEmail" to user.email,
                    "boundDeviceId" to deviceId,
                    "activatedAt" to FieldValue.serverTimestamp(),
                    "expiresAt" to computedExpiryMillis?.let { Timestamp(Date(it)) },
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            } else {
                mapOf<String, Any?>(
                    "boundEmail" to user.email,
                    "boundDeviceId" to deviceId,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            }

            db.document(licensePath).update(licenseUpdates).awaitTask()

            val userUpdates = mapOf<String, Any?>(
                "uid" to user.uid,
                "email" to user.email,
                "displayName" to user.displayName,
                "activeLicenseCode" to normalizedCode,
                "deviceId" to deviceId,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            db.document(userPath).set(userUpdates, SetOptions.merge()).awaitTask()

            val refreshedSnap = db.document(licensePath).get().awaitTask()
            val refreshed = refreshedSnap.toObject(
                LicenseRecord::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            ) ?: record.copy(
                boundUserId = user.uid,
                boundEmail = user.email,
                boundDeviceId = deviceId,
                expiresAt = computedExpiryMillis?.let { Timestamp(Date(it)) }
            )
            Result.success(refreshed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, licensePath)
            Result.failure(e)
        }
    }

    suspend fun createLicenseCode(
        duration: LicenseDuration,
        note: String = "",
    ): Result<LicenseRecord> {
        val user = auth.currentUser
        if (user == null || !LicenseValidator.isAdminEmail(user.email, user.isEmailVerified)) {
            return Result.failure(SecurityException("Solo el administrador autorizado puede generar códigos."))
        }

        val cleanNote = note.trim().take(120)
        val code = LicenseValidator.generateRandomCode()
        val path = "${LicenseConstants.COLLECTION_LICENSES}/$code"
        val payload = mapOf<String, Any?>(
            "code" to code,
            "durationType" to duration.storageKey,
            "durationLabel" to duration.labelEs,
            "status" to LicenseStatus.ACTIVE.storageKey,
            "createdByEmail" to LicenseConstants.ADMIN_EMAIL,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
            "activatedAt" to null,
            "expiresAt" to null,
            "boundUserId" to null,
            "boundEmail" to null,
            "boundDeviceId" to null,
            "note" to cleanNote
        )

        return try {
            db.document(path).set(payload).awaitTask()
            val snap = db.document(path).get().awaitTask()
            val created = snap.toObject(
                LicenseRecord::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            ) ?: LicenseRecord(
                code = code,
                durationType = duration.storageKey,
                durationLabel = duration.labelEs,
                status = LicenseStatus.ACTIVE.storageKey,
                createdByEmail = LicenseConstants.ADMIN_EMAIL,
                note = cleanNote
            )
            Result.success(created)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun setLicenseStatus(code: String, status: LicenseStatus): Result<Unit> {
        val normalized = LicenseValidator.normalizeCode(code)
        val path = "${LicenseConstants.COLLECTION_LICENSES}/$normalized"
        return try {
            db.document(path).update(
                mapOf(
                    "status" to status.storageKey,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).awaitTask()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun extendLicense(record: LicenseRecord, extraDuration: LicenseDuration): Result<Unit> {
        val normalized = LicenseValidator.normalizeCode(record.code)
        val path = "${LicenseConstants.COLLECTION_LICENSES}/$normalized"
        val now = System.currentTimeMillis()
        val newExpiresAt = if (extraDuration == LicenseDuration.FOREVER) {
            null
        } else {
            val extended = LicenseValidator.extendExpiryMillis(record.expiresAtMillis(), extraDuration, now)
            extended?.let { Timestamp(Date(it)) }
        }

        val updates = if (extraDuration == LicenseDuration.FOREVER) {
            mapOf<String, Any?>(
                "status" to LicenseStatus.ACTIVE.storageKey,
                "durationType" to LicenseDuration.FOREVER.storageKey,
                "durationLabel" to LicenseDuration.FOREVER.labelEs,
                "expiresAt" to null,
                "updatedAt" to FieldValue.serverTimestamp()
            )
        } else {
            val nextDurationType = if (record.durationEnum() == LicenseDuration.FOREVER) {
                extraDuration
            } else {
                record.durationEnum()
            }
            mapOf<String, Any?>(
                "status" to LicenseStatus.ACTIVE.storageKey,
                "durationType" to nextDurationType.storageKey,
                "durationLabel" to nextDurationType.labelEs,
                "expiresAt" to newExpiresAt,
                "updatedAt" to FieldValue.serverTimestamp()
            )
        }

        return try {
            db.document(path).update(updates).awaitTask()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun unbindLicenseDevice(code: String): Result<Unit> {
        val normalized = LicenseValidator.normalizeCode(code)
        val path = "${LicenseConstants.COLLECTION_LICENSES}/$normalized"
        return try {
            db.document(path).update(
                mapOf(
                    "boundUserId" to null,
                    "boundEmail" to null,
                    "boundDeviceId" to null,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).awaitTask()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    private suspend fun upsertUserMetadata(user: FirebaseUser) {
        val path = "${LicenseConstants.COLLECTION_USERS}/${user.uid}"
        val deviceId = getOrCreateDeviceId()
        val payload = mapOf<String, Any?>(
            "uid" to user.uid,
            "email" to user.email,
            "displayName" to user.displayName,
            "deviceId" to deviceId,
            "updatedAt" to FieldValue.serverTimestamp()
        )
        runCatching {
            db.document(path).set(payload, SetOptions.merge()).awaitTask()
        }.onFailure { error ->
            handleFirestoreError(error, OperationType.WRITE, path)
        }
    }

    companion object {
        private const val DEVICE_PREFS = "anthi_license_device_prefs"
        private const val KEY_DEVICE_ID = "device_id_v1"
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
