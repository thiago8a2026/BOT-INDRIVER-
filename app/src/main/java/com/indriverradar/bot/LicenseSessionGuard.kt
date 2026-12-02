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
 * Guardia central que monitorea en tiempo real el token guardado en SharedPreferences
 * contra Firebase (tokens/{codigo}) y bloquea el bot/burbuja si expira o es bloqueado.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object LicenseSessionGuard {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _evaluationFlow = MutableStateFlow(
        LicenseEvaluationResult(
            authorized = false,
            state = EffectiveLicenseState.NO_LICENSE,
            message = "Ingresa tu código de acceso para activar la aplicación."
        )
    )
    val evaluationFlow: StateFlow<LicenseEvaluationResult> = _evaluationFlow.asStateFlow()

    private val _isAuthorizedFlow = MutableStateFlow(false)
    val isAuthorizedFlow: StateFlow<Boolean> = _isAuthorizedFlow.asStateFlow()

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
        val expiry = eval.expiresAtMillis ?: return false
        return nowMillis < expiry
    }

    suspend fun revalidateNow(context: Context): LicenseEvaluationResult {
        val appContext = context.applicationContext
        ensureStarted(appContext)
        val result = LicenseRepository(appContext).validateSavedTokenAgainstServer()
        applyEvaluation(appContext, result)
        return result
    }

    fun revalidateAsync(context: Context) {
        val appContext = context.applicationContext
        ensureStarted(appContext)
        scope.launch {
            val result = LicenseRepository(appContext).validateSavedTokenAgainstServer()
            applyEvaluation(appContext, result)
        }
    }

    private fun startRealtimeWatch(appContext: Context) {
        val repository = LicenseRepository(appContext)
        val deviceId = repository.getDeviceId()

        scope.launch {
            repository.observeSavedTokenCode()
                .flatMapLatest { savedCode ->
                    val code = savedCode?.takeIf { it.isNotBlank() }
                    if (code == null) {
                        flowOf(
                            LicenseEvaluationResult(
                                authorized = false,
                                state = EffectiveLicenseState.NO_LICENSE,
                                message = "Ingresa tu código de acceso para activar la aplicación."
                            )
                        )
                    } else {
                        repository.observeToken(code)
                            .flatMapLatest { record ->
                                val evaluated = if (record == null) {
                                    LicenseEvaluationResult(
                                        authorized = false,
                                        state = EffectiveLicenseState.NOT_FOUND,
                                        message = "El código ($code) no existe en Firebase [not-found]."
                                    )
                                } else {
                                    TokenValidator.evaluateToken(
                                        record = record,
                                        deviceId = deviceId,
                                        nowMillis = System.currentTimeMillis()
                                    )
                                }
                                flowOf(evaluated)
                            }
                            .catch { error ->
                                emit(
                                    LicenseEvaluationResult(
                                        authorized = false,
                                        state = EffectiveLicenseState.ERROR,
                                        message = repository.formatFirebaseError(error)
                                    )
                                )
                            }
                    }
                }
                .catch { error ->
                    emit(
                        LicenseEvaluationResult(
                            authorized = false,
                            state = EffectiveLicenseState.ERROR,
                            message = repository.formatFirebaseError(error)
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
        if (!evaluation.authorized || expiryMillis == null) {
            return
        }

        val remainingMs = expiryMillis - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            val expiredResult = evaluation.copy(
                authorized = false,
                state = EffectiveLicenseState.EXPIRED,
                message = "Tu código expiró el ${TokenValidator.formatDateShort(expiryMillis)}."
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
                message = "Tu código expiró el ${TokenValidator.formatDateShort(expiryMillis)}."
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
