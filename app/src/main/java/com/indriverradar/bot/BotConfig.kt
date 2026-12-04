package com.indriverradar.bot

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Perfiles de automatización disponibles sin mezclar configuraciones.
 */
enum class BotProfile(val storageValue: String) {
    INDRIVER("indriver"),
    RAPID_FIRE("rapid_fire");

    companion object {
        fun fromStorage(value: String?): BotProfile {
            return entries.firstOrNull { it.storageValue == value } ?: INDRIVER
        }
    }
}

/**
 * Modelo inmutable con parámetros independientes para el perfil inDriver y el perfil Disparo Rápido.
 * Tiempos estandarizados en milisegundos para reacción ágil sin rebotes ni bloqueos inválidos.
 */
data class BotSettings(
    val activeProfile: BotProfile = BotProfile.INDRIVER,
    val maxPickupKm: Double = BotConfig.DEFAULT_MAX_PICKUP_KM,
    val ratePer1Km: Double = 0.0,
    val serviceFloorFare: Double = 0.0,
    val inDriverFallbackTripKm: Double = BotConfig.DEFAULT_FALLBACK_TRIP_KM,
    val rejectIntermediateStops: Boolean = true,
    val intermediateStopMultiplier: Double = BotConfig.DEFAULT_INTERMEDIATE_STOP_MULTIPLIER,
    val minDelayMs: Long = BotConfig.DEFAULT_RAPID_COOLDOWN_MS,
    val maxDelayMs: Long = BotConfig.MAX_RAPID_COOLDOWN_MS,
    // Coordenada (X, Y) calibrada opcional como respaldo para el botón Aceptar en pantalla detalle inDriver
    val inDriverAcceptX: Int = 0,
    val inDriverAcceptY: Int = 0,
    // Coordenada (X, Y) opcional de respaldo para el ícono del lápiz de contraoferta en inDriver
    val inDriverPencilX: Int = 0,
    val inDriverPencilY: Int = 0,
    // Coordenada (X, Y) opcional de respaldo para el botón Ofertar/Enviar de contraoferta en inDriver
    val inDriverSubmitX: Int = 0,
    val inDriverSubmitY: Int = 0,
    // Puntero flotante manual para deslizar tarifas sugeridas en inDriver
    val swipePointerEnabled: Boolean = true,
    val swipePointerX: Int = 0,
    val swipePointerY: Int = 0,
    // Contraoferta automática mediante ícono del lápiz en inDriver
    val counterOfferEnabled: Boolean = true,
    val counterOfferMaxMarginPercent: Int = BotConfig.DEFAULT_COUNTER_OFFER_MARGIN_PERCENT,
    val botEnabled: Boolean = false,
    // Configuración exclusiva del perfil Disparo Rápido / Aviso Superior (P1000)
    val rapidTargetPackage: String = "",
    val rapidTriggerText: String = "Aceptar,Tomar,SERVICIO DISPONIBLE",
    val rapidTriggerViewId: String = "",
    val rapidDirectCoordinateMode: Boolean = false,
    val rapidTapX: Int = 540,
    val rapidTapY: Int = 1800,
    // Duración de toque estandarizada (5 ms - 10 ms)
    val rapidGestureDurationMs: Long = BotConfig.DEFAULT_RAPID_GESTURE_DURATION_MS,
    // Anti-rebote estandarizado (80 ms - 120 ms)
    val rapidCooldownMs: Long = BotConfig.DEFAULT_RAPID_COOLDOWN_MS,
    // Bloqueo tras detectar "NO DISPONIBLE" (30000 ms)
    val rapidLockoutCooldownMs: Long = BotConfig.DEFAULT_RAPID_LOCKOUT_MS,
    // Filtros opcionales DESACTIVADOS por defecto para no bloquear avisos válidos
    val rapidEnableOptionalFilters: Boolean = false,
)

/**
 * Repositorio reactivo respaldado por SharedPreferences para persistir configuraciones
 * de ambos perfiles y compartir estado en tiempo real entre MainActivity, FloatingBubbleService
 * e InDriverAccessibilityService.
 */
object BotConfig {

    const val MIN_RAPID_GESTURE_DURATION_MS = 5L
    const val MAX_RAPID_GESTURE_DURATION_MS = 10L
    const val DEFAULT_RAPID_GESTURE_DURATION_MS = 8L

    const val MIN_RAPID_COOLDOWN_MS = 80L
    const val MAX_RAPID_COOLDOWN_MS = 120L
    const val DEFAULT_RAPID_COOLDOWN_MS = 100L

    const val MIN_RAPID_LOCKOUT_MS = 1000L
    const val DEFAULT_RAPID_LOCKOUT_MS = 30_000L
    const val INDRIVER_UNAVAILABLE_LOCKOUT_MS = 30_000L
    const val DEFAULT_MAX_PICKUP_KM = 1.5
    const val DEFAULT_FALLBACK_TRIP_KM = 2.0
    const val DEFAULT_COUNTER_OFFER_MARGIN_PERCENT = 25
    const val MAX_COUNTER_OFFER_MARGIN_PERCENT = 90
    const val DEFAULT_INTERMEDIATE_STOP_MULTIPLIER = 1.25
    const val MIN_INTERMEDIATE_STOP_MULTIPLIER = 1.0
    const val MAX_INTERMEDIATE_STOP_MULTIPLIER = 3.0

    private const val PREFS_NAME = "indriver_radar_bot_prefs"
    private const val KEY_TIMINGS_V3_MIGRATED = "timings_v3_migrated"
    private const val KEY_LOCKOUT_30S_V4_MIGRATED = "lockout_30s_v4_migrated"
    private const val KEY_ACTIVE_PROFILE = "active_profile"
    private const val KEY_MAX_PICKUP_METERS = "max_pickup_meters"
    private const val KEY_MAX_PICKUP_KM = "max_pickup_km"
    private const val KEY_MIN_RATE_PER_KM = "min_rate_per_km"
    private const val KEY_SERVICE_FLOOR_FARE = "service_floor_fare"
    private const val KEY_FALLBACK_TRIP_KM = "indriver_fallback_trip_km"
    private const val KEY_REJECT_INTERMEDIATE_STOPS = "reject_intermediate_stops"
    private const val KEY_INTERMEDIATE_STOP_MULTIPLIER = "intermediate_stop_multiplier"
    private const val KEY_MIN_DELAY_MS = "min_delay_ms"
    private const val KEY_MAX_DELAY_MS = "max_delay_ms"
    private const val KEY_INDRIVER_ACCEPT_X = "indriver_accept_x"
    private const val KEY_INDRIVER_ACCEPT_Y = "indriver_accept_y"
    private const val KEY_INDRIVER_PENCIL_X = "indriver_pencil_x"
    private const val KEY_INDRIVER_PENCIL_Y = "indriver_pencil_y"
    private const val KEY_INDRIVER_SUBMIT_X = "indriver_submit_x"
    private const val KEY_INDRIVER_SUBMIT_Y = "indriver_submit_y"
    private const val KEY_SWIPE_POINTER_ENABLED = "swipe_pointer_enabled"
    private const val KEY_SWIPE_POINTER_X = "swipe_pointer_x"
    private const val KEY_SWIPE_POINTER_Y = "swipe_pointer_y"
    private const val KEY_COUNTER_OFFER_ENABLED = "counter_offer_enabled"
    private const val KEY_COUNTER_OFFER_MARGIN_PERCENT = "counter_offer_margin_percent"
    private const val KEY_BOT_ENABLED = "bot_enabled"

    private const val KEY_RAPID_TARGET_PACKAGE = "rapid_target_package"
    private const val KEY_RAPID_TRIGGER_TEXT = "rapid_trigger_text"
    private const val KEY_RAPID_TRIGGER_VIEW_ID = "rapid_trigger_view_id"
    private const val KEY_RAPID_DIRECT_COORDINATE_MODE = "rapid_direct_coordinate_mode"
    private const val KEY_RAPID_TAP_X = "rapid_tap_x"
    private const val KEY_RAPID_TAP_Y = "rapid_tap_y"
    private const val KEY_RAPID_GESTURE_DURATION_MS = "rapid_gesture_duration_ms"
    private const val KEY_RAPID_COOLDOWN_MS = "rapid_cooldown_ms"
    private const val KEY_RAPID_LOCKOUT_COOLDOWN_MS = "rapid_lockout_cooldown_ms"
    private const val KEY_RAPID_ENABLE_OPTIONAL_FILTERS = "rapid_enable_optional_filters"

    private val _settingsFlow = MutableStateFlow(BotSettings())
    val settingsFlow: StateFlow<BotSettings> = _settingsFlow.asStateFlow()

    private val _acceptedCountFlow = MutableStateFlow(0)
    val acceptedCountFlow: StateFlow<Int> = _acceptedCountFlow.asStateFlow()

    private val _bubbleRunningFlow = MutableStateFlow(false)
    val bubbleRunningFlow: StateFlow<Boolean> = _bubbleRunningFlow.asStateFlow()

    private val _lastOfferSummaryFlow = MutableStateFlow("Última oferta: sin lecturas aún")
    val lastOfferSummaryFlow: StateFlow<String> = _lastOfferSummaryFlow.asStateFlow()

    @Volatile
    private var initialized = false

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun init(context: Context): BotSettings {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    val sp = prefs(context)
                    migrateLegacyTimingsIfNeeded(sp)
                    _settingsFlow.value = readFromPrefs(sp)
                    initialized = true
                }
            }
        }
        return _settingsFlow.value
    }

    fun getSettings(context: Context): BotSettings {
        return if (initialized) _settingsFlow.value else init(context)
    }

    fun saveSettings(context: Context, settings: BotSettings) {
        val safeMaxPickupKm = settings.maxPickupKm.takeIf { it.isFinite() && it >= 0.0 }
            ?: DEFAULT_MAX_PICKUP_KM
        val safeRatePer1Km = settings.ratePer1Km.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val safeServiceFloor = settings.serviceFloorFare.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val safeFallbackTripKm = settings.inDriverFallbackTripKm.takeIf { it.isFinite() && it >= 0.0 }
            ?: DEFAULT_FALLBACK_TRIP_KM
        val safeStopMultiplier = settings.intermediateStopMultiplier
            .takeIf { it.isFinite() }
            ?.coerceIn(MIN_INTERMEDIATE_STOP_MULTIPLIER, MAX_INTERMEDIATE_STOP_MULTIPLIER)
            ?: DEFAULT_INTERMEDIATE_STOP_MULTIPLIER
        val safeMinDelay = settings.minDelayMs.coerceAtLeast(0L)

        val normalized = settings.copy(
            maxPickupKm = safeMaxPickupKm,
            ratePer1Km = safeRatePer1Km,
            serviceFloorFare = safeServiceFloor,
            inDriverFallbackTripKm = safeFallbackTripKm,
            intermediateStopMultiplier = safeStopMultiplier,
            minDelayMs = safeMinDelay,
            maxDelayMs = settings.maxDelayMs.coerceAtLeast(safeMinDelay),
            inDriverAcceptX = settings.inDriverAcceptX.coerceAtLeast(0),
            inDriverAcceptY = settings.inDriverAcceptY.coerceAtLeast(0),
            inDriverPencilX = settings.inDriverPencilX.coerceAtLeast(0),
            inDriverPencilY = settings.inDriverPencilY.coerceAtLeast(0),
            inDriverSubmitX = settings.inDriverSubmitX.coerceAtLeast(0),
            inDriverSubmitY = settings.inDriverSubmitY.coerceAtLeast(0),
            swipePointerX = settings.swipePointerX.coerceAtLeast(0),
            swipePointerY = settings.swipePointerY.coerceAtLeast(0),
            counterOfferMaxMarginPercent = settings.counterOfferMaxMarginPercent.coerceIn(
                0,
                MAX_COUNTER_OFFER_MARGIN_PERCENT
            ),
            rapidTargetPackage = settings.rapidTargetPackage.trim(),
            rapidTriggerText = settings.rapidTriggerText.trim(),
            rapidTriggerViewId = settings.rapidTriggerViewId.trim(),
            rapidTapX = settings.rapidTapX.coerceAtLeast(0),
            rapidTapY = settings.rapidTapY.coerceAtLeast(0),
            rapidGestureDurationMs = settings.rapidGestureDurationMs.coerceIn(
                MIN_RAPID_GESTURE_DURATION_MS,
                MAX_RAPID_GESTURE_DURATION_MS
            ),
            rapidCooldownMs = settings.rapidCooldownMs.coerceIn(
                MIN_RAPID_COOLDOWN_MS,
                MAX_RAPID_COOLDOWN_MS
            ),
            rapidLockoutCooldownMs = settings.rapidLockoutCooldownMs.coerceAtLeast(MIN_RAPID_LOCKOUT_MS),
        )
        prefs(context).edit()
            .putBoolean(KEY_TIMINGS_V3_MIGRATED, true)
            .putBoolean(KEY_LOCKOUT_30S_V4_MIGRATED, true)
            .putString(KEY_ACTIVE_PROFILE, normalized.activeProfile.storageValue)
            .putFloat(KEY_MAX_PICKUP_KM, normalized.maxPickupKm.toFloat())
            .putFloat(KEY_MIN_RATE_PER_KM, normalized.ratePer1Km.toFloat())
            .putFloat(KEY_SERVICE_FLOOR_FARE, normalized.serviceFloorFare.toFloat())
            .putFloat(KEY_FALLBACK_TRIP_KM, normalized.inDriverFallbackTripKm.toFloat())
            .putBoolean(KEY_REJECT_INTERMEDIATE_STOPS, normalized.rejectIntermediateStops)
            .putFloat(KEY_INTERMEDIATE_STOP_MULTIPLIER, normalized.intermediateStopMultiplier.toFloat())
            .putLong(KEY_MIN_DELAY_MS, normalized.minDelayMs)
            .putLong(KEY_MAX_DELAY_MS, normalized.maxDelayMs)
            .putInt(KEY_INDRIVER_ACCEPT_X, normalized.inDriverAcceptX)
            .putInt(KEY_INDRIVER_ACCEPT_Y, normalized.inDriverAcceptY)
            .putInt(KEY_INDRIVER_PENCIL_X, normalized.inDriverPencilX)
            .putInt(KEY_INDRIVER_PENCIL_Y, normalized.inDriverPencilY)
            .putInt(KEY_INDRIVER_SUBMIT_X, normalized.inDriverSubmitX)
            .putInt(KEY_INDRIVER_SUBMIT_Y, normalized.inDriverSubmitY)
            .putBoolean(KEY_SWIPE_POINTER_ENABLED, normalized.swipePointerEnabled)
            .putInt(KEY_SWIPE_POINTER_X, normalized.swipePointerX)
            .putInt(KEY_SWIPE_POINTER_Y, normalized.swipePointerY)
            .putBoolean(KEY_COUNTER_OFFER_ENABLED, normalized.counterOfferEnabled)
            .putInt(KEY_COUNTER_OFFER_MARGIN_PERCENT, normalized.counterOfferMaxMarginPercent)
            .putBoolean(KEY_BOT_ENABLED, normalized.botEnabled)
            .putString(KEY_RAPID_TARGET_PACKAGE, normalized.rapidTargetPackage)
            .putString(KEY_RAPID_TRIGGER_TEXT, normalized.rapidTriggerText)
            .putString(KEY_RAPID_TRIGGER_VIEW_ID, normalized.rapidTriggerViewId)
            .putBoolean(KEY_RAPID_DIRECT_COORDINATE_MODE, normalized.rapidDirectCoordinateMode)
            .putInt(KEY_RAPID_TAP_X, normalized.rapidTapX)
            .putInt(KEY_RAPID_TAP_Y, normalized.rapidTapY)
            .putLong(KEY_RAPID_GESTURE_DURATION_MS, normalized.rapidGestureDurationMs)
            .putLong(KEY_RAPID_COOLDOWN_MS, normalized.rapidCooldownMs)
            .putLong(KEY_RAPID_LOCKOUT_COOLDOWN_MS, normalized.rapidLockoutCooldownMs)
            .putBoolean(KEY_RAPID_ENABLE_OPTIONAL_FILTERS, normalized.rapidEnableOptionalFilters)
            .apply()

        initialized = true
        _settingsFlow.value = normalized
    }

    fun setActiveProfile(context: Context, profile: BotProfile) {
        val current = getSettings(context)
        if (current.activeProfile == profile) return
        saveSettings(context, current.copy(activeProfile = profile))
    }

    fun setBotEnabled(context: Context, enabled: Boolean) {
        val current = getSettings(context)
        if (current.botEnabled == enabled) return
        saveSettings(context, current.copy(botEnabled = enabled))
    }

    fun updateLiveRatePer1Km(context: Context, ratePerKm: Double) {
        val safeRate = if (ratePerKm.isFinite() && ratePerKm > 0.0) ratePerKm else 0.0
        val current = getSettings(context)
        if (kotlin.math.abs(current.ratePer1Km - safeRate) < 1e-6) return
        saveSettings(context, current.copy(ratePer1Km = safeRate))
    }

    fun updateLiveMaxPickupKm(context: Context, maxPickupKm: Double) {
        if (!maxPickupKm.isFinite() || maxPickupKm < 0.0) return
        val current = getSettings(context)
        if (kotlin.math.abs(current.maxPickupKm - maxPickupKm) < 1e-6) return
        saveSettings(context, current.copy(maxPickupKm = maxPickupKm))
    }

    fun setRapidDirectCoordinateMode(context: Context, enabled: Boolean) {
        val current = getSettings(context)
        if (current.rapidDirectCoordinateMode == enabled) return
        saveSettings(context, current.copy(rapidDirectCoordinateMode = enabled))
    }

    fun setSwipePointerEnabled(context: Context, enabled: Boolean) {
        val current = getSettings(context)
        if (current.swipePointerEnabled == enabled) return
        saveSettings(context, current.copy(swipePointerEnabled = enabled))
    }

    fun saveSwipePointerCoords(context: Context, x: Int, y: Int) {
        val safeX = x.coerceAtLeast(1)
        val safeY = y.coerceAtLeast(1)
        val current = getSettings(context)
        if (current.swipePointerX == safeX && current.swipePointerY == safeY) return
        saveSettings(context, current.copy(swipePointerX = safeX, swipePointerY = safeY))
    }

    fun incrementAcceptedCount(): Int {
        val next = _acceptedCountFlow.value + 1
        _acceptedCountFlow.value = next
        return next
    }

    fun resetSessionCounter() {
        _acceptedCountFlow.value = 0
    }

    fun setBubbleRunning(running: Boolean) {
        _bubbleRunningFlow.value = running
    }

    fun updateLastOfferSummary(summary: String) {
        _lastOfferSummaryFlow.value = summary
    }

    private fun migrateLegacyTimingsIfNeeded(sp: SharedPreferences) {
        val needV3 = !sp.getBoolean(KEY_TIMINGS_V3_MIGRATED, false)
        val needV4 = !sp.getBoolean(KEY_LOCKOUT_30S_V4_MIGRATED, false)
        if (!needV3 && !needV4) return

        val editor = sp.edit()
            .putBoolean(KEY_TIMINGS_V3_MIGRATED, true)
            .putBoolean(KEY_LOCKOUT_30S_V4_MIGRATED, true)

        if (needV3) {
            if (sp.contains(KEY_RAPID_COOLDOWN_MS)) {
                val oldCooldown = sp.getLong(KEY_RAPID_COOLDOWN_MS, DEFAULT_RAPID_COOLDOWN_MS)
                if (oldCooldown !in MIN_RAPID_COOLDOWN_MS..MAX_RAPID_COOLDOWN_MS) {
                    editor.putLong(KEY_RAPID_COOLDOWN_MS, DEFAULT_RAPID_COOLDOWN_MS)
                }
            }
            if (sp.contains(KEY_RAPID_GESTURE_DURATION_MS)) {
                val oldDuration = sp.getLong(KEY_RAPID_GESTURE_DURATION_MS, DEFAULT_RAPID_GESTURE_DURATION_MS)
                if (oldDuration !in MIN_RAPID_GESTURE_DURATION_MS..MAX_RAPID_GESTURE_DURATION_MS) {
                    editor.putLong(KEY_RAPID_GESTURE_DURATION_MS, DEFAULT_RAPID_GESTURE_DURATION_MS)
                }
            }
        }

        if (needV4) {
            if (sp.contains(KEY_RAPID_LOCKOUT_COOLDOWN_MS)) {
                val oldLockout = sp.getLong(KEY_RAPID_LOCKOUT_COOLDOWN_MS, DEFAULT_RAPID_LOCKOUT_MS)
                if (oldLockout < DEFAULT_RAPID_LOCKOUT_MS) {
                    editor.putLong(KEY_RAPID_LOCKOUT_COOLDOWN_MS, DEFAULT_RAPID_LOCKOUT_MS)
                }
            }
        }
        editor.apply()
    }

    private fun readFromPrefs(sp: SharedPreferences): BotSettings {
        val defaults = BotSettings()
        val storedPickupKm = when {
            sp.contains(KEY_MAX_PICKUP_KM) -> sp.getFloat(KEY_MAX_PICKUP_KM, defaults.maxPickupKm.toFloat())
                .toDouble()
                .takeIf { it.isFinite() && it >= 0.0 } ?: defaults.maxPickupKm
            sp.contains(KEY_MAX_PICKUP_METERS) -> {
                val legacyMeters = sp.getInt(KEY_MAX_PICKUP_METERS, 500)
                if (legacyMeters == 500) defaults.maxPickupKm else (legacyMeters / 1000.0).coerceAtLeast(0.0)
            }
            else -> defaults.maxPickupKm
        }
        return BotSettings(
            activeProfile = BotProfile.fromStorage(
                sp.getString(KEY_ACTIVE_PROFILE, defaults.activeProfile.storageValue)
            ),
            maxPickupKm = storedPickupKm,
            ratePer1Km = sp.getFloat(KEY_MIN_RATE_PER_KM, 0f)
                .toDouble()
                .takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
            serviceFloorFare = sp.getFloat(KEY_SERVICE_FLOOR_FARE, defaults.serviceFloorFare.toFloat())
                .toDouble()
                .takeIf { it.isFinite() && it >= 0.0 } ?: defaults.serviceFloorFare,
            inDriverFallbackTripKm = sp.getFloat(KEY_FALLBACK_TRIP_KM, defaults.inDriverFallbackTripKm.toFloat())
                .toDouble()
                .takeIf { it.isFinite() && it >= 0.0 } ?: defaults.inDriverFallbackTripKm,
            rejectIntermediateStops = sp.getBoolean(
                KEY_REJECT_INTERMEDIATE_STOPS,
                defaults.rejectIntermediateStops
            ),
            intermediateStopMultiplier = sp.getFloat(
                KEY_INTERMEDIATE_STOP_MULTIPLIER,
                defaults.intermediateStopMultiplier.toFloat()
            ).toDouble()
                .takeIf { it.isFinite() }
                ?.coerceIn(MIN_INTERMEDIATE_STOP_MULTIPLIER, MAX_INTERMEDIATE_STOP_MULTIPLIER)
                ?: defaults.intermediateStopMultiplier,
            minDelayMs = sp.getLong(KEY_MIN_DELAY_MS, defaults.minDelayMs),
            maxDelayMs = sp.getLong(KEY_MAX_DELAY_MS, defaults.maxDelayMs),
            inDriverAcceptX = sp.getInt(KEY_INDRIVER_ACCEPT_X, defaults.inDriverAcceptX),
            inDriverAcceptY = sp.getInt(KEY_INDRIVER_ACCEPT_Y, defaults.inDriverAcceptY),
            inDriverPencilX = sp.getInt(KEY_INDRIVER_PENCIL_X, defaults.inDriverPencilX),
            inDriverPencilY = sp.getInt(KEY_INDRIVER_PENCIL_Y, defaults.inDriverPencilY),
            inDriverSubmitX = sp.getInt(KEY_INDRIVER_SUBMIT_X, defaults.inDriverSubmitX),
            inDriverSubmitY = sp.getInt(KEY_INDRIVER_SUBMIT_Y, defaults.inDriverSubmitY),
            swipePointerEnabled = sp.getBoolean(KEY_SWIPE_POINTER_ENABLED, defaults.swipePointerEnabled),
            swipePointerX = sp.getInt(KEY_SWIPE_POINTER_X, defaults.swipePointerX),
            swipePointerY = sp.getInt(KEY_SWIPE_POINTER_Y, defaults.swipePointerY),
            counterOfferEnabled = sp.getBoolean(KEY_COUNTER_OFFER_ENABLED, defaults.counterOfferEnabled),
            counterOfferMaxMarginPercent = sp.getInt(
                KEY_COUNTER_OFFER_MARGIN_PERCENT,
                defaults.counterOfferMaxMarginPercent
            ).coerceIn(0, MAX_COUNTER_OFFER_MARGIN_PERCENT),
            botEnabled = sp.getBoolean(KEY_BOT_ENABLED, defaults.botEnabled),
            rapidTargetPackage = sp.getString(KEY_RAPID_TARGET_PACKAGE, defaults.rapidTargetPackage).orEmpty(),
            rapidTriggerText = sp.getString(KEY_RAPID_TRIGGER_TEXT, defaults.rapidTriggerText).orEmpty(),
            rapidTriggerViewId = sp.getString(KEY_RAPID_TRIGGER_VIEW_ID, defaults.rapidTriggerViewId).orEmpty(),
            rapidDirectCoordinateMode = sp.getBoolean(
                KEY_RAPID_DIRECT_COORDINATE_MODE,
                defaults.rapidDirectCoordinateMode
            ),
            rapidTapX = sp.getInt(KEY_RAPID_TAP_X, defaults.rapidTapX),
            rapidTapY = sp.getInt(KEY_RAPID_TAP_Y, defaults.rapidTapY),
            rapidGestureDurationMs = sp.getLong(
                KEY_RAPID_GESTURE_DURATION_MS,
                defaults.rapidGestureDurationMs
            ).coerceIn(MIN_RAPID_GESTURE_DURATION_MS, MAX_RAPID_GESTURE_DURATION_MS),
            rapidCooldownMs = sp.getLong(KEY_RAPID_COOLDOWN_MS, defaults.rapidCooldownMs)
                .coerceIn(MIN_RAPID_COOLDOWN_MS, MAX_RAPID_COOLDOWN_MS),
            rapidLockoutCooldownMs = sp.getLong(
                KEY_RAPID_LOCKOUT_COOLDOWN_MS,
                defaults.rapidLockoutCooldownMs
            ).coerceAtLeast(MIN_RAPID_LOCKOUT_MS),
            rapidEnableOptionalFilters = sp.getBoolean(
                KEY_RAPID_ENABLE_OPTIONAL_FILTERS,
                defaults.rapidEnableOptionalFilters
            ),
        )
    }
}
