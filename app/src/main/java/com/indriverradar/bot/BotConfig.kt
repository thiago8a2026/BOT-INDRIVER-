package com.indriverradar.bot

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Modelo inmutable con todos los parámetros configurables del bot.
 */
data class BotSettings(
    val maxPickupMeters: Int = 500,
    val minTripMeters: Int = 300,
    val maxTripMeters: Int = 15000,
    val minRatePerKm: Double = 1800.0,
    val maxRatePerKm: Double = 2300.0,
    val minDelayMs: Long = 350L,
    val maxDelayMs: Long = 650L,
    val botEnabled: Boolean = false,
)

/**
 * Repositorio reactivo respaldado por SharedPreferences para persistir la configuración
 * y compartir estado en tiempo real entre MainActivity, FloatingBubbleService y AccessibilityService.
 */
object BotConfig {

    private const val PREFS_NAME = "indriver_radar_bot_prefs"
    private const val KEY_MAX_PICKUP_METERS = "max_pickup_meters"
    private const val KEY_MIN_TRIP_METERS = "min_trip_meters"
    private const val KEY_MAX_TRIP_METERS = "max_trip_meters"
    private const val KEY_MIN_RATE_PER_KM = "min_rate_per_km"
    private const val KEY_MAX_RATE_PER_KM = "max_rate_per_km"
    private const val KEY_MIN_DELAY_MS = "min_delay_ms"
    private const val KEY_MAX_DELAY_MS = "max_delay_ms"
    private const val KEY_BOT_ENABLED = "bot_enabled"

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
                    _settingsFlow.value = readFromPrefs(prefs(context))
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
        val normalized = settings.copy(
            maxPickupMeters = settings.maxPickupMeters.coerceAtLeast(0),
            minTripMeters = settings.minTripMeters.coerceAtLeast(1),
            maxTripMeters = settings.maxTripMeters.coerceAtLeast(settings.minTripMeters.coerceAtLeast(1)),
            minRatePerKm = settings.minRatePerKm.coerceAtLeast(0.0),
            maxRatePerKm = settings.maxRatePerKm.coerceAtLeast(settings.minRatePerKm.coerceAtLeast(0.0)),
            minDelayMs = settings.minDelayMs.coerceAtLeast(0L),
            maxDelayMs = settings.maxDelayMs.coerceAtLeast(settings.minDelayMs.coerceAtLeast(0L)),
        )
        prefs(context).edit()
            .putInt(KEY_MAX_PICKUP_METERS, normalized.maxPickupMeters)
            .putInt(KEY_MIN_TRIP_METERS, normalized.minTripMeters)
            .putInt(KEY_MAX_TRIP_METERS, normalized.maxTripMeters)
            .putFloat(KEY_MIN_RATE_PER_KM, normalized.minRatePerKm.toFloat())
            .putFloat(KEY_MAX_RATE_PER_KM, normalized.maxRatePerKm.toFloat())
            .putLong(KEY_MIN_DELAY_MS, normalized.minDelayMs)
            .putLong(KEY_MAX_DELAY_MS, normalized.maxDelayMs)
            .putBoolean(KEY_BOT_ENABLED, normalized.botEnabled)
            .apply()

        initialized = true
        _settingsFlow.value = normalized
    }

    fun setBotEnabled(context: Context, enabled: Boolean) {
        val current = getSettings(context)
        if (current.botEnabled == enabled) return
        saveSettings(context, current.copy(botEnabled = enabled))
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

    private fun readFromPrefs(sp: SharedPreferences): BotSettings {
        val defaults = BotSettings()
        return BotSettings(
            maxPickupMeters = sp.getInt(KEY_MAX_PICKUP_METERS, defaults.maxPickupMeters),
            minTripMeters = sp.getInt(KEY_MIN_TRIP_METERS, defaults.minTripMeters),
            maxTripMeters = sp.getInt(KEY_MAX_TRIP_METERS, defaults.maxTripMeters),
            minRatePerKm = sp.getFloat(KEY_MIN_RATE_PER_KM, defaults.minRatePerKm.toFloat()).toDouble(),
            maxRatePerKm = sp.getFloat(KEY_MAX_RATE_PER_KM, defaults.maxRatePerKm.toFloat()).toDouble(),
            minDelayMs = sp.getLong(KEY_MIN_DELAY_MS, defaults.minDelayMs),
            maxDelayMs = sp.getLong(KEY_MAX_DELAY_MS, defaults.maxDelayMs),
            botEnabled = sp.getBoolean(KEY_BOT_ENABLED, defaults.botEnabled),
        )
    }
}
