package com.indriverradar.bot

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * Guardia central en tiempo real que bloquea el bot y la burbuja flotante
 * en cuanto la licencia vence, es pausada/revocada por el administrador o se cierra sesión.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object LicenseSessionGuard {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _evaluationFlow = MutableStateFlow(
        LicenseEvaluationResult(
            authorized = false,
            state = EffectiveLicenseState.UNAUTHENTICATED,
            message = "Inicia sesión con Google y activa tu código de licencia."
        )
    )
    val evaluationFlow: StateFlow<LicenseEvaluationResult> = _evaluationFlow.asStateFlow()

    private val _isAuthorizedFlow = MutableStateFlow(false)
    val isAuthorizedFlow: StateFlow<Boolean> = _isAuthorizedFlow.asStateFlow()

    private val _isAdminFlow = MutableStateFlow(false)
    val isAdminFlow: StateFlow<Boolean> = _isAdminFlow.asStateFlow()

    @Volatile
    private var started = false

    @Volatile
    private var expiryWatchJob: Job? = null

    fun ensureStarted(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            startRealtimeWatch(context.applicationContext)
        }
    }

    fun isOperationAuthorized(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val eval = _evaluationFlow.value
        if (!eval.authorized) return false
        if (eval.state == EffectiveLicenseState.ADMIN_BYPASS) return true
        val expiry = eval.expiresAtMillis
        return expiry == null || nowMillis < expiry
    }

    private fun startRealtimeWatch(appContext: Context) {
        val repository = LicenseRepository(appContext)
        val deviceId = repository.getOrCreateDeviceId()

        scope.launch {
            repository.observeAuthUser()
                .flatMapLatest { user ->
                    if (user == null) {
                        _isAdminFlow.value = false
                        flowOf(
                            LicenseEvaluationResult(
                                authorized = false,
                                state = EffectiveLicenseState.UNAUTHENTICATED,
                                message = "Inicia sesión con Google para usar la app."
                            )
                        )
                    } else if (LicenseValidator.isAdminEmail(user.email, user.isEmailVerified)) {
                        _isAdminFlow.value = true
                        flowOf(
                            LicenseEvaluationResult(
                                authorized = true,
                                state = EffectiveLicenseState.ADMIN_BYPASS,
                                message = "Superpoder de Administrador activo (${user.email})."
                            )
                        )
                    } else {
                        _isAdminFlow.value = false
                        repository.observeUserProfile(user.uid)
                            .flatMapLatest { profile ->
                                val activeCode = profile?.activeLicenseCode?.takeIf { it.isNotBlank() }
                                if (activeCode == null) {
                                    flowOf(
                                        LicenseEvaluationResult(
                                            authorized = false,
                                            state = EffectiveLicenseState.NO_LICENSE,
                                            message = "Ingresa un código de licencia para activar la aplicación."
                                        )
                                    )
                                } else {
                                    repository.observeLicense(activeCode)
                                        .flatMapLatest { record ->
                                            val evaluated = if (record == null) {
                                                LicenseEvaluationResult(
                                                    authorized = false,
                                                    state = EffectiveLicenseState.NOT_FOUND,
                                                    message = "El código vinculado ($activeCode) ya no existe."
                                                )
                                            } else {
                                                LicenseValidator.evaluateCodeForUser(
                                                    record = record,
                                                    userId = user.uid,
                                                    deviceId = deviceId,
                                                    nowMillis = System.currentTimeMillis()
                                                )
                                            }
                                            flowOf(evaluated)
                                        }
                                }
                            }
                    }
                }
                .catch { error ->
                    emit(
                        LicenseEvaluationResult(
                            authorized = false,
                            state = EffectiveLicenseState.ERROR,
                            message = "Error validando licencia: ${error.localizedMessage ?: "conexión requerida"}"
                        )
                    )
                }
                .collect { evaluation ->
                    applyEvaluation(appContext, evaluation)
                }
        }
    }

    private fun applyEvaluation(appContext: Context, evaluation: LicenseEvaluationResult) {
        _evaluationFlow.value = evaluation
        _isAuthorizedFlow.value = evaluation.authorized
        scheduleExpiryEnforcement(appContext, evaluation)

        if (!evaluation.authorized) {
            enforceLockout(appContext, evaluation.message)
        }
    }

    private fun scheduleExpiryEnforcement(appContext: Context, evaluation: LicenseEvaluationResult) {
        expiryWatchJob?.cancel()
        val expiryMillis = evaluation.expiresAtMillis
        if (!evaluation.authorized ||
            evaluation.state == EffectiveLicenseState.ADMIN_BYPASS ||
            expiryMillis == null
        ) {
            return
        }

        val remainingMs = expiryMillis - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            val expiredResult = evaluation.copy(
                authorized = false,
                state = EffectiveLicenseState.EXPIRED,
                message = "Tu licencia venció el ${LicenseValidator.formatDateShort(expiryMillis)}."
            )
            _evaluationFlow.value = expiredResult
            _isAuthorizedFlow.value = false
            enforceLockout(appContext, expiredResult.message)
            return
        }

        expiryWatchJob = scope.launch {
            var remaining = remainingMs
            while (remaining > 0L) {
                val slice = minOf(remaining, 30_000L)
                delay(slice)
                remaining = expiryMillis - System.currentTimeMillis()
            }
            val expiredResult = evaluation.copy(
                authorized = false,
                state = EffectiveLicenseState.EXPIRED,
                message = "Tu licencia venció el ${LicenseValidator.formatDateShort(expiryMillis)}."
            )
            _evaluationFlow.value = expiredResult
            _isAuthorizedFlow.value = false
            enforceLockout(appContext, expiredResult.message)
        }
    }

    private fun enforceLockout(appContext: Context, reason: String) {
        BotConfig.init(appContext)
        BotConfig.setBotEnabled(appContext, false)
        BotConfig.updateLastOfferSummary("Bloqueado: $reason")
        if (BotConfig.bubbleRunningFlow.value) {
            runCatching {
                appContext.stopService(Intent(appContext, FloatingBubbleService::class.java))
            }
        }
    }
}
