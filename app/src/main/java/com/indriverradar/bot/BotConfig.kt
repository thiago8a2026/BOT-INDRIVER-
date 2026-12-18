package com.indriverradar.bot

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

import org.json.JSONObject

data class DriverServiceAlertState(
    val active: Boolean = false,
    val packageName: String = "",
    val title: String = "",
    val message: String = "",
    val contentIntent: PendingIntent? = null,
    val detectedAtMs: Long = 0L,
    val alertId: Long = 0L,
)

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
 * Configuración de disparo P1000.
 */
data class RapidProfileConfig(
    val targetPackage: String = "",
    val triggerText: String = "SERVICIO DISPONIBLE,NUEVO SERVICIO,DRIVER TU TAXI BGA",
    val triggerViewId: String = "",
    val directCoordinateMode: Boolean = false,
    val tapX: Int = 540,
    val tapY: Int = 1800,
    val gestureDurationMs: Long = BotConfig.DEFAULT_RAPID_GESTURE_DURATION_MS,
    val cooldownMs: Long = BotConfig.DEFAULT_RAPID_COOLDOWN_MS,
    val lockoutCooldownMs: Long = BotConfig.DEFAULT_RAPID_LOCKOUT_MS,
    val enableOptionalFilters: Boolean = false,
)

/**
 * Modelo inmutable con parámetros del bot P1000.
 */
data class BotSettings(
    val activeProfile: BotProfile = BotProfile.RAPID_FIRE,
    val activeProfileId: String = BotConfig.PROFILE_RAPID_FIRE,
    val maxPickupKm: Double = BotConfig.DEFAULT_MAX_PICKUP_KM,
    val minTripKm: Double = 0.0,
    val maxTripKm: Double = 0.0,
    val minFare: Double = 0.0,
    val maxFare: Double = 0.0,
    val ratePer1Km: Double = 0.0,
    val serviceFloorFare: Double = 0.0,
    val inDriverFallbackTripKm: Double = BotConfig.DEFAULT_FALLBACK_TRIP_KM,
    val rejectIntermediateStops: Boolean = true,
    val intermediateStopMultiplier: Double = BotConfig.DEFAULT_INTERMEDIATE_STOP_MULTIPLIER,
    val minDelayMs: Long = 0L,
    val maxDelayMs: Long = 0L,
    val swipePointerEnabled: Boolean = true,
    val swipePointerX: Int = 0,
    val swipePointerY: Int = 0,
    val counterOfferEnabled: Boolean = true,
    val counterOfferMaxMarginPercent: Int = BotConfig.DEFAULT_COUNTER_OFFER_MARGIN_PERCENT,
    val botEnabled: Boolean = false,
    val rapidProfiles: Map<String, RapidProfileConfig> = BotConfig.defaultRapidProfiles(),
    // Configuración exclusiva de P1000
    val rapidTargetPackage: String = "",
    val rapidTriggerText: String = "SERVICIO DISPONIBLE,NUEVO SERVICIO,DRIVER TU TAXI BGA",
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
) {
    fun rapidConfigFor(profileId: String = activeProfileId): RapidProfileConfig {
        return rapidProfiles[profileId] ?: RapidProfileConfig(
            targetPackage = rapidTargetPackage,
            triggerText = rapidTriggerText,
            triggerViewId = rapidTriggerViewId,
            directCoordinateMode = rapidDirectCoordinateMode,
            tapX = rapidTapX,
            tapY = rapidTapY,
            gestureDurationMs = rapidGestureDurationMs,
            cooldownMs = rapidCooldownMs,
            lockoutCooldownMs = rapidLockoutCooldownMs,
            enableOptionalFilters = rapidEnableOptionalFilters,
        )
    }

    fun effectiveRapidSettings(profileId: String = activeProfileId): BotSettings {
        val cfg = rapidProfiles[profileId] ?: return this
        return copy(
            rapidTargetPackage = cfg.targetPackage,
            rapidTriggerText = cfg.triggerText,
            rapidTriggerViewId = cfg.triggerViewId,
            rapidDirectCoordinateMode = cfg.directCoordinateMode,
            rapidTapX = cfg.tapX,
            rapidTapY = cfg.tapY,
            rapidGestureDurationMs = cfg.gestureDurationMs,
            rapidCooldownMs = cfg.cooldownMs,
            rapidLockoutCooldownMs = cfg.lockoutCooldownMs,
            rapidEnableOptionalFilters = cfg.enableOptionalFilters,
        )
    }
}

/**
 * Repositorio reactivo respaldado por SharedPreferences para persistir configuraciones
 * de ambos perfiles y compartir estado en tiempo real entre MainActivity, FloatingBubbleService
 * e InDriverAccessibilityService.
 */
object BotConfig {

    const val PROFILE_RAPID_FIRE = "rapid_fire"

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

    fun defaultRapidProfiles(): Map<String, RapidProfileConfig> = mapOf(
        PROFILE_RAPID_FIRE to RapidProfileConfig(
            triggerText = "SERVICIO DISPONIBLE,NUEVO SERVICIO,DRIVER TU TAXI BGA",
            directCoordinateMode = false,
        ),
    )

    private const val PREFS_NAME = "indriver_radar_bot_prefs"
    private const val KEY_TIMINGS_V3_MIGRATED = "timings_v3_migrated"
    private const val KEY_LOCKOUT_30S_V4_MIGRATED = "lockout_30s_v4_migrated"
    private const val KEY_ACTIVE_PROFILE = "active_profile"
    private const val KEY_ACTIVE_PROFILE_ID = "active_profile_id"
    private const val KEY_RAPID_PROFILES_JSON = "rapid_profiles_json"
    private const val KEY_MAX_PICKUP_METERS = "max_pickup_meters"
    private const val KEY_MAX_PICKUP_KM = "max_pickup_km"
    private const val KEY_MIN_TRIP_KM = "min_trip_km"
    private const val KEY_MAX_TRIP_KM = "max_trip_km"
    private const val KEY_MIN_FARE = "min_fare"
    private const val KEY_MAX_FARE = "max_fare"
    private const val KEY_MIN_RATE_PER_KM = "min_rate_per_km"
    private const val KEY_SERVICE_FLOOR_FARE = "service_floor_fare"
    private const val KEY_FALLBACK_TRIP_KM = "indriver_fallback_trip_km"
    private const val KEY_REJECT_INTERMEDIATE_STOPS = "reject_intermediate_stops"
    private const val KEY_INTERMEDIATE_STOP_MULTIPLIER = "intermediate_stop_multiplier"
    private const val KEY_MIN_DELAY_MS = "min_delay_ms"
    private const val KEY_MAX_DELAY_MS = "max_delay_ms"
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

    private val _accessibilityConnectedFlow = MutableStateFlow(false)
    val accessibilityConnectedFlow: StateFlow<Boolean> = _accessibilityConnectedFlow.asStateFlow()

    private val _notificationListenerConnectedFlow = MutableStateFlow(false)
    val notificationListenerConnectedFlow: StateFlow<Boolean> = _notificationListenerConnectedFlow.asStateFlow()

    private val _activeServiceAlertFlow = MutableStateFlow(DriverServiceAlertState())
    val activeServiceAlertFlow: StateFlow<DriverServiceAlertState> = _activeServiceAlertFlow.asStateFlow()

    private val _lastDetectedDriverPackageFlow = MutableStateFlow("")
    val lastDetectedDriverPackageFlow: StateFlow<String> = _lastDetectedDriverPackageFlow.asStateFlow()

    private val _alertLockoutUntilFlow = MutableStateFlow(0L)
    val alertLockoutUntilFlow: StateFlow<Long> = _alertLockoutUntilFlow.asStateFlow()

    private val _lastOfferSummaryFlow = MutableStateFlow("Última alerta: sin lecturas aún")
    val lastOfferSummaryFlow: StateFlow<String> = _lastOfferSummaryFlow.asStateFlow()

    @Volatile
    private var initialized = false

    private const val KEY_LAST_DRIVER_PKG = "last_detected_driver_pkg"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun init(context: Context): BotSettings {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    val sp = prefs(context)
                    migrateLegacyTimingsIfNeeded(sp)
                    _settingsFlow.value = readFromPrefs(sp)
                    _lastDetectedDriverPackageFlow.value = sp.getString(KEY_LAST_DRIVER_PKG, "").orEmpty()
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
        val safeMinTripKm = settings.minTripKm.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val safeMaxTripKm = settings.maxTripKm.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val safeMinFare = settings.minFare.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val safeMaxFare = settings.maxFare.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val safeRatePer1Km = settings.ratePer1Km.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val safeServiceFloor = settings.serviceFloorFare.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val safeFallbackTripKm = settings.inDriverFallbackTripKm.takeIf { it.isFinite() && it >= 0.0 }
            ?: DEFAULT_FALLBACK_TRIP_KM
        val safeStopMultiplier = settings.intermediateStopMultiplier
            .takeIf { it.isFinite() }
            ?.coerceIn(MIN_INTERMEDIATE_STOP_MULTIPLIER, MAX_INTERMEDIATE_STOP_MULTIPLIER)
            ?: DEFAULT_INTERMEDIATE_STOP_MULTIPLIER
        val safeMinDelay = settings.minDelayMs.coerceAtLeast(0L)

        val safeProfileId = PROFILE_RAPID_FIRE
        val syncedProfile = BotProfile.RAPID_FIRE
        val safeRapidProfiles = normalizeRapidProfiles(settings.rapidProfiles)

        val normalized = settings.copy(
            activeProfile = syncedProfile,
            activeProfileId = safeProfileId,
            maxPickupKm = safeMaxPickupKm,
            minTripKm = safeMinTripKm,
            maxTripKm = safeMaxTripKm,
            minFare = safeMinFare,
            maxFare = safeMaxFare,
            ratePer1Km = safeRatePer1Km,
            serviceFloorFare = safeServiceFloor,
            inDriverFallbackTripKm = safeFallbackTripKm,
            intermediateStopMultiplier = safeStopMultiplier,
            minDelayMs = safeMinDelay,
            maxDelayMs = settings.maxDelayMs.coerceAtLeast(safeMinDelay),
            swipePointerX = settings.swipePointerX.coerceAtLeast(0),
            swipePointerY = settings.swipePointerY.coerceAtLeast(0),
            counterOfferMaxMarginPercent = settings.counterOfferMaxMarginPercent.coerceIn(
                0,
                MAX_COUNTER_OFFER_MARGIN_PERCENT
            ),
            rapidProfiles = safeRapidProfiles,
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
            .putString(KEY_ACTIVE_PROFILE_ID, normalized.activeProfileId)
            .putString(KEY_RAPID_PROFILES_JSON, serializeRapidProfiles(normalized.rapidProfiles))
            .putFloat(KEY_MAX_PICKUP_KM, normalized.maxPickupKm.toFloat())
            .putFloat(KEY_MIN_TRIP_KM, normalized.minTripKm.toFloat())
            .putFloat(KEY_MAX_TRIP_KM, normalized.maxTripKm.toFloat())
            .putFloat(KEY_MIN_FARE, normalized.minFare.toFloat())
            .putFloat(KEY_MAX_FARE, normalized.maxFare.toFloat())
            .putFloat(KEY_MIN_RATE_PER_KM, normalized.ratePer1Km.toFloat())
            .putFloat(KEY_SERVICE_FLOOR_FARE, normalized.serviceFloorFare.toFloat())
            .putFloat(KEY_FALLBACK_TRIP_KM, normalized.inDriverFallbackTripKm.toFloat())
            .putBoolean(KEY_REJECT_INTERMEDIATE_STOPS, normalized.rejectIntermediateStops)
            .putFloat(KEY_INTERMEDIATE_STOP_MULTIPLIER, normalized.intermediateStopMultiplier.toFloat())
            .putLong(KEY_MIN_DELAY_MS, normalized.minDelayMs)
            .putLong(KEY_MAX_DELAY_MS, normalized.maxDelayMs)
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

    fun setActiveProfile(context: Context, @Suppress("UNUSED_PARAMETER") profile: BotProfile) {
        setActiveProfileId(context, PROFILE_RAPID_FIRE, syncOverlay = true)
    }

    fun setActiveProfileId(
        context: Context,
        @Suppress("UNUSED_PARAMETER") profileId: String,
        @Suppress("UNUSED_PARAMETER") syncOverlay: Boolean = true,
    ) {
        val cleanId = PROFILE_RAPID_FIRE
        val current = getSettings(context)
        val changed = current.activeProfileId != cleanId || current.activeProfile != BotProfile.RAPID_FIRE
        if (changed) {
            saveSettings(
                context,
                current.copy(
                    activeProfile = BotProfile.RAPID_FIRE,
                    activeProfileId = cleanId
                )
            )
            InDriverAccessibilityService.onActiveProfileChanged(cleanId)
        }
    }

    fun saveRapidProfileConfig(
        context: Context,
        profileId: String,
        config: RapidProfileConfig,
    ) {
        val current = getSettings(context)
        val cleanId = profileId.trim().ifEmpty { PROFILE_RAPID_FIRE }
        val updatedMap = current.rapidProfiles + (cleanId to normalizeRapidProfile(config))
        val updated = if (cleanId == PROFILE_RAPID_FIRE) {
            current.copy(
                rapidProfiles = updatedMap,
                rapidTargetPackage = config.targetPackage.trim(),
                rapidTriggerText = config.triggerText.trim(),
                rapidTriggerViewId = config.triggerViewId.trim(),
                rapidDirectCoordinateMode = config.directCoordinateMode,
                rapidTapX = config.tapX.coerceAtLeast(0),
                rapidTapY = config.tapY.coerceAtLeast(0),
                rapidGestureDurationMs = config.gestureDurationMs,
                rapidCooldownMs = config.cooldownMs,
                rapidLockoutCooldownMs = config.lockoutCooldownMs,
                rapidEnableOptionalFilters = config.enableOptionalFilters,
            )
        } else {
            current.copy(rapidProfiles = updatedMap)
        }
        saveSettings(context, updated)
    }

    fun setBotEnabled(context: Context, enabled: Boolean) {
        val current = getSettings(context)
        if (current.botEnabled == enabled) return
        saveSettings(context, current.copy(botEnabled = enabled))
        InDriverAccessibilityService.onBotEnabledChanged(enabled)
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

    fun setAccessibilityConnected(connected: Boolean) {
        _accessibilityConnectedFlow.value = connected
    }

    fun syncAccessibilityState(context: Context): Boolean {
        val enabled = isAccessibilityServiceEnabled(context) || InDriverAccessibilityService.isConnected()
        _accessibilityConnectedFlow.value = enabled
        return enabled
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return false
        val enabledServices = manager.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )
        val pkg = context.packageName
        val fullName = "$pkg/${InDriverAccessibilityService::class.java.name}"
        val shortName = "$pkg/.InDriverAccessibilityService"
        return enabledServices.any {
            it.id == fullName ||
                it.id == shortName ||
                it.resolveInfo?.serviceInfo?.name == InDriverAccessibilityService::class.java.name
        }
    }

    fun setNotificationListenerConnected(connected: Boolean) {
        _notificationListenerConnectedFlow.value = connected
    }

    fun syncNotificationListenerState(context: Context): Boolean {
        val enabled = isNotificationListenerEnabled(context) || DriverNotificationListenerService.isConnected()
        _notificationListenerConnectedFlow.value = enabled
        return enabled
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val enabledListeners = runCatching {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        if (enabledListeners.isBlank()) return false
        val cn = ComponentName(context, DriverNotificationListenerService::class.java)
        val fullName = cn.flattenToString()
        val shortName = cn.flattenToShortString()
        return enabledListeners.split(':').any { entry ->
            val trimmed = entry.trim()
            trimmed.equals(fullName, ignoreCase = true) ||
                trimmed.equals(shortName, ignoreCase = true) ||
                ComponentName.unflattenFromString(trimmed) == cn
        }
    }

    fun setLastDetectedDriverPackage(context: Context, packageName: String) {
        val clean = packageName.trim()
        if (clean.isEmpty() || clean == context.packageName) return
        if (_lastDetectedDriverPackageFlow.value != clean) {
            _lastDetectedDriverPackageFlow.value = clean
            prefs(context).edit().putString(KEY_LAST_DRIVER_PKG, clean).apply()
        }
    }

    fun resolveTargetPackage(context: Context): String {
        val configured = getSettings(context).rapidTargetPackage.trim()
        if (configured.isNotEmpty()) return configured
        val alertPkg = _activeServiceAlertFlow.value.packageName.trim()
        if (alertPkg.isNotEmpty()) return alertPkg
        return _lastDetectedDriverPackageFlow.value.trim()
    }

    fun publishServiceAlert(
        packageName: String,
        title: String,
        message: String,
        contentIntent: PendingIntent?,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val nextId = _activeServiceAlertFlow.value.alertId + 1L
        _activeServiceAlertFlow.value = DriverServiceAlertState(
            active = true,
            packageName = packageName.trim(),
            title = title.trim(),
            message = message.trim(),
            contentIntent = contentIntent,
            detectedAtMs = nowMs,
            alertId = nextId
        )
    }

    fun clearActiveServiceAlert() {
        val current = _activeServiceAlertFlow.value
        if (current.active) {
            _activeServiceAlertFlow.value = current.copy(active = false)
        }
    }

    fun activateAlertLockout(
        lockoutMs: Long,
        reason: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        val safeLockout = lockoutMs.coerceAtLeast(DEFAULT_RAPID_LOCKOUT_MS)
        val until = maxOf(_alertLockoutUntilFlow.value, nowMs + safeLockout)
        _alertLockoutUntilFlow.value = until
        val seconds = (safeLockout / 1000L).coerceAtLeast(1L)
        _lastOfferSummaryFlow.value = "$reason • Pausa automática ${seconds}s"
        return until
    }

    fun isAlertLockoutActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs < _alertLockoutUntilFlow.value
    }

    fun launchDriverAppOrIntent(
        context: Context,
        contentIntent: PendingIntent? = _activeServiceAlertFlow.value.contentIntent,
        explicitPackageName: String = "",
    ): Boolean {
        if (contentIntent != null) {
            val sent = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val opts = ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                        )
                    contentIntent.send(context, 0, null, null, null, null, opts.toBundle())
                } else {
                    contentIntent.send()
                }
                true
            }.getOrDefault(false)
            if (sent) return true
        }

        val targetPkg = explicitPackageName.trim()
            .ifEmpty { resolveTargetPackage(context) }
        if (targetPkg.isEmpty()) return false

        val launchIntent = context.packageManager.getLaunchIntentForPackage(targetPkg)
            ?: return false
        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        )
        return runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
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
        val storedProfileId = PROFILE_RAPID_FIRE
        val syncedBotProfile = BotProfile.RAPID_FIRE

        val legacyRapid = RapidProfileConfig(
            targetPackage = sp.getString(KEY_RAPID_TARGET_PACKAGE, defaults.rapidTargetPackage).orEmpty(),
            triggerText = sp.getString(KEY_RAPID_TRIGGER_TEXT, defaults.rapidTriggerText).orEmpty(),
            triggerViewId = sp.getString(KEY_RAPID_TRIGGER_VIEW_ID, defaults.rapidTriggerViewId).orEmpty(),
            directCoordinateMode = sp.getBoolean(KEY_RAPID_DIRECT_COORDINATE_MODE, defaults.rapidDirectCoordinateMode),
            tapX = sp.getInt(KEY_RAPID_TAP_X, defaults.rapidTapX),
            tapY = sp.getInt(KEY_RAPID_TAP_Y, defaults.rapidTapY),
            gestureDurationMs = sp.getLong(KEY_RAPID_GESTURE_DURATION_MS, defaults.rapidGestureDurationMs)
                .coerceIn(MIN_RAPID_GESTURE_DURATION_MS, MAX_RAPID_GESTURE_DURATION_MS),
            cooldownMs = sp.getLong(KEY_RAPID_COOLDOWN_MS, defaults.rapidCooldownMs)
                .coerceIn(MIN_RAPID_COOLDOWN_MS, MAX_RAPID_COOLDOWN_MS),
            lockoutCooldownMs = sp.getLong(KEY_RAPID_LOCKOUT_COOLDOWN_MS, defaults.rapidLockoutCooldownMs)
                .coerceAtLeast(MIN_RAPID_LOCKOUT_MS),
            enableOptionalFilters = sp.getBoolean(KEY_RAPID_ENABLE_OPTIONAL_FILTERS, defaults.rapidEnableOptionalFilters),
        )
        val parsedRapidMap = deserializeRapidProfiles(sp.getString(KEY_RAPID_PROFILES_JSON, null), legacyRapid)

        return BotSettings(
            activeProfile = syncedBotProfile,
            activeProfileId = storedProfileId,
            maxPickupKm = storedPickupKm,
            minTripKm = sp.getFloat(KEY_MIN_TRIP_KM, 0f).toDouble().takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
            maxTripKm = sp.getFloat(KEY_MAX_TRIP_KM, 0f).toDouble().takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
            minFare = sp.getFloat(KEY_MIN_FARE, 0f).toDouble().takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
            maxFare = sp.getFloat(KEY_MAX_FARE, 0f).toDouble().takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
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
            swipePointerEnabled = sp.getBoolean(KEY_SWIPE_POINTER_ENABLED, defaults.swipePointerEnabled),
            swipePointerX = sp.getInt(KEY_SWIPE_POINTER_X, defaults.swipePointerX),
            swipePointerY = sp.getInt(KEY_SWIPE_POINTER_Y, defaults.swipePointerY),
            counterOfferEnabled = sp.getBoolean(KEY_COUNTER_OFFER_ENABLED, defaults.counterOfferEnabled),
            counterOfferMaxMarginPercent = sp.getInt(
                KEY_COUNTER_OFFER_MARGIN_PERCENT,
                defaults.counterOfferMaxMarginPercent
            ).coerceIn(0, MAX_COUNTER_OFFER_MARGIN_PERCENT),
            botEnabled = sp.getBoolean(KEY_BOT_ENABLED, defaults.botEnabled),
            rapidProfiles = parsedRapidMap,
            rapidTargetPackage = legacyRapid.targetPackage,
            rapidTriggerText = legacyRapid.triggerText,
            rapidTriggerViewId = legacyRapid.triggerViewId,
            rapidDirectCoordinateMode = legacyRapid.directCoordinateMode,
            rapidTapX = legacyRapid.tapX,
            rapidTapY = legacyRapid.tapY,
            rapidGestureDurationMs = legacyRapid.gestureDurationMs,
            rapidCooldownMs = legacyRapid.cooldownMs,
            rapidLockoutCooldownMs = legacyRapid.lockoutCooldownMs,
            rapidEnableOptionalFilters = legacyRapid.enableOptionalFilters,
        )
    }

    private fun normalizeRapidProfile(cfg: RapidProfileConfig): RapidProfileConfig {
        return cfg.copy(
            targetPackage = cfg.targetPackage.trim(),
            triggerText = cfg.triggerText.trim(),
            triggerViewId = cfg.triggerViewId.trim(),
            tapX = cfg.tapX.coerceAtLeast(0),
            tapY = cfg.tapY.coerceAtLeast(0),
            gestureDurationMs = cfg.gestureDurationMs.coerceIn(
                MIN_RAPID_GESTURE_DURATION_MS,
                MAX_RAPID_GESTURE_DURATION_MS
            ),
            cooldownMs = cfg.cooldownMs.coerceIn(MIN_RAPID_COOLDOWN_MS, MAX_RAPID_COOLDOWN_MS),
            lockoutCooldownMs = cfg.lockoutCooldownMs.coerceAtLeast(MIN_RAPID_LOCKOUT_MS),
        )
    }

    private fun normalizeRapidProfiles(map: Map<String, RapidProfileConfig>): Map<String, RapidProfileConfig> {
        val rapid = map[PROFILE_RAPID_FIRE]?.let(::normalizeRapidProfile)
            ?: defaultRapidProfiles().getValue(PROFILE_RAPID_FIRE)
        return mapOf(PROFILE_RAPID_FIRE to rapid)
    }

    private fun serializeRapidProfiles(map: Map<String, RapidProfileConfig>): String {
        val root = JSONObject()
        for ((id, cfg) in map) {
            root.put(
                id,
                JSONObject().apply {
                    put("pkg", cfg.targetPackage)
                    put("txt", cfg.triggerText)
                    put("vid", cfg.triggerViewId)
                    put("direct", cfg.directCoordinateMode)
                    put("x", cfg.tapX)
                    put("y", cfg.tapY)
                    put("dur", cfg.gestureDurationMs)
                    put("cd", cfg.cooldownMs)
                    put("lock", cfg.lockoutCooldownMs)
                    put("opt", cfg.enableOptionalFilters)
                }
            )
        }
        return root.toString()
    }

    private fun deserializeRapidProfiles(
        raw: String?,
        legacyRapid: RapidProfileConfig,
    ): Map<String, RapidProfileConfig> {
        val out = defaultRapidProfiles().toMutableMap()
        out[PROFILE_RAPID_FIRE] = normalizeRapidProfile(legacyRapid)
        if (raw.isNullOrBlank()) return out
        return runCatching {
            val root = JSONObject(raw)
            val keys = root.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val obj = root.optJSONObject(id) ?: continue
                out[id] = normalizeRapidProfile(
                    RapidProfileConfig(
                        targetPackage = obj.optString("pkg", ""),
                        triggerText = obj.optString("txt", "Aceptar,Tomar,SERVICIO DISPONIBLE"),
                        triggerViewId = obj.optString("vid", ""),
                        directCoordinateMode = obj.optBoolean("direct", false),
                        tapX = obj.optInt("x", 540),
                        tapY = obj.optInt("y", 1800),
                        gestureDurationMs = obj.optLong("dur", DEFAULT_RAPID_GESTURE_DURATION_MS),
                        cooldownMs = obj.optLong("cd", DEFAULT_RAPID_COOLDOWN_MS),
                        lockoutCooldownMs = obj.optLong("lock", DEFAULT_RAPID_LOCKOUT_MS),
                        enableOptionalFilters = obj.optBoolean("opt", false),
                    )
                )
            }
            out
        }.getOrDefault(out)
    }
}
