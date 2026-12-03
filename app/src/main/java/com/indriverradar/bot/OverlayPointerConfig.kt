package com.indriverradar.bot

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class OverlayPointerKind {
    HORIZONTAL,
    VERTICAL,
    TAP
}

enum class HorizontalSwipeDir(val storageValue: String, val badge: String) {
    RIGHT_TO_LEFT("r2l", "←"),
    LEFT_TO_RIGHT("l2r", "→");

    fun toggled(): HorizontalSwipeDir =
        if (this == RIGHT_TO_LEFT) LEFT_TO_RIGHT else RIGHT_TO_LEFT

    companion object {
        fun fromStorage(raw: String?): HorizontalSwipeDir =
            entries.firstOrNull { it.storageValue == raw } ?: RIGHT_TO_LEFT
    }
}

enum class VerticalSwipeDir(val storageValue: String, val badge: String) {
    BOTTOM_TO_TOP("b2t", "↑"),
    TOP_TO_BOTTOM("t2b", "↓");

    fun toggled(): VerticalSwipeDir =
        if (this == BOTTOM_TO_TOP) TOP_TO_BOTTOM else BOTTOM_TO_TOP

    companion object {
        fun fromStorage(raw: String?): VerticalSwipeDir =
            entries.firstOrNull { it.storageValue == raw } ?: BOTTOM_TO_TOP
    }
}

data class OverlayPointerState(
    val enabled: Boolean,
    val x: Int,
    val y: Int,
)

data class OverlayProfilePointers(
    val id: String,
    val name: String,
    val horizontal: OverlayPointerState,
    val vertical: OverlayPointerState,
    val tap: OverlayPointerState,
    val horizontalDir: HorizontalSwipeDir = HorizontalSwipeDir.RIGHT_TO_LEFT,
    val verticalDir: VerticalSwipeDir = VerticalSwipeDir.BOTTOM_TO_TOP,
) {
    fun pointerFor(kind: OverlayPointerKind): OverlayPointerState = when (kind) {
        OverlayPointerKind.HORIZONTAL -> horizontal
        OverlayPointerKind.VERTICAL -> vertical
        OverlayPointerKind.TAP -> tap
    }

    fun withPointer(kind: OverlayPointerKind, state: OverlayPointerState): OverlayProfilePointers =
        when (kind) {
            OverlayPointerKind.HORIZONTAL -> copy(horizontal = state)
            OverlayPointerKind.VERTICAL -> copy(vertical = state)
            OverlayPointerKind.TAP -> copy(tap = state)
        }
}

data class OverlayPointerBundle(
    val activeProfileId: String,
    val locked: Boolean,
    val panelExpanded: Boolean,
    val profiles: List<OverlayProfilePointers>,
) {
    val activeProfile: OverlayProfilePointers
        get() = profiles.firstOrNull { it.id == activeProfileId } ?: profiles.first()
}

/**
 * Repositorio independiente por perfil/aplicación para los punteros flotantes del overlay:
 * inDriver, Móvil, Taxsur, Sivo, Pemil y perfiles personalizados.
 */
object OverlayPointerConfig {

    private const val PREFS_NAME = "anthi_overlay_pointers_prefs"
    private const val KEY_ACTIVE_PROFILE_ID = "active_profile_id"
    private const val KEY_POINTERS_LOCKED = "pointers_locked"
    private const val KEY_PANEL_EXPANDED = "panel_expanded"
    private const val KEY_PROFILES_JSON = "profiles_json"

    private val _bundleFlow = MutableStateFlow(defaultBundle())
    val bundleFlow: StateFlow<OverlayPointerBundle> = _bundleFlow.asStateFlow()

    @Volatile
    private var initialized = false

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun init(context: Context): OverlayPointerBundle {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    val loaded = readBundle(context)
                    _bundleFlow.value = loaded
                    initialized = true
                }
            }
        }
        return _bundleFlow.value
    }

    fun getBundle(context: Context): OverlayPointerBundle {
        return if (initialized) _bundleFlow.value else init(context)
    }

    fun selectProfile(context: Context, profileId: String) {
        val current = getBundle(context)
        if (current.profiles.none { it.id == profileId }) return
        if (current.activeProfileId == profileId) return
        saveBundle(context, current.copy(activeProfileId = profileId))
    }

    fun toggleLocked(context: Context): Boolean {
        val current = getBundle(context)
        val next = !current.locked
        saveBundle(context, current.copy(locked = next))
        return next
    }

    fun togglePanelExpanded(context: Context): Boolean {
        val current = getBundle(context)
        val next = !current.panelExpanded
        saveBundle(context, current.copy(panelExpanded = next))
        return next
    }

    fun togglePointerEnabled(context: Context, kind: OverlayPointerKind) {
        val current = getBundle(context)
        val updatedProfiles = current.profiles.map { profile ->
            if (profile.id == current.activeProfileId) {
                val ptr = profile.pointerFor(kind)
                profile.withPointer(kind, ptr.copy(enabled = !ptr.enabled))
            } else {
                profile
            }
        }
        saveBundle(context, current.copy(profiles = updatedProfiles))
    }

    fun toggleHorizontalDir(context: Context): HorizontalSwipeDir {
        val current = getBundle(context)
        var resultingDir = HorizontalSwipeDir.RIGHT_TO_LEFT
        val updatedProfiles = current.profiles.map { profile ->
            if (profile.id == current.activeProfileId) {
                resultingDir = profile.horizontalDir.toggled()
                profile.copy(horizontalDir = resultingDir)
            } else {
                profile
            }
        }
        saveBundle(context, current.copy(profiles = updatedProfiles))
        return resultingDir
    }

    fun toggleVerticalDir(context: Context): VerticalSwipeDir {
        val current = getBundle(context)
        var resultingDir = VerticalSwipeDir.BOTTOM_TO_TOP
        val updatedProfiles = current.profiles.map { profile ->
            if (profile.id == current.activeProfileId) {
                resultingDir = profile.verticalDir.toggled()
                profile.copy(verticalDir = resultingDir)
            } else {
                profile
            }
        }
        saveBundle(context, current.copy(profiles = updatedProfiles))
        return resultingDir
    }

    fun savePointerCoords(context: Context, kind: OverlayPointerKind, x: Int, y: Int) {
        val safeX = x.coerceAtLeast(1)
        val safeY = y.coerceAtLeast(1)
        val current = getBundle(context)
        val active = current.activeProfile
        val existing = active.pointerFor(kind)
        if (existing.x == safeX && existing.y == safeY) return

        val updatedProfiles = current.profiles.map { profile ->
            if (profile.id == active.id) {
                profile.withPointer(kind, existing.copy(x = safeX, y = safeY))
            } else {
                profile
            }
        }
        saveBundle(context, current.copy(profiles = updatedProfiles))
        if (active.id == "indriver" && kind == OverlayPointerKind.HORIZONTAL) {
            BotConfig.saveSwipePointerCoords(context, safeX, safeY)
        }
    }

    fun renameActiveProfile(context: Context, rawName: String): OverlayProfilePointers? {
        val clean = rawName.trim().take(16)
        if (clean.isEmpty()) return null
        val current = getBundle(context)
        var renamed: OverlayProfilePointers? = null
        val updated = current.profiles.map { profile ->
            if (profile.id == current.activeProfileId) {
                profile.copy(name = clean).also { renamed = it }
            } else {
                profile
            }
        }
        saveBundle(context, current.copy(profiles = updated))
        return renamed
    }

    fun addCustomProfile(context: Context, rawName: String): OverlayProfilePointers? {
        val clean = rawName.trim().take(16)
        if (clean.isEmpty()) return null
        val current = getBundle(context)
        val newProfile = OverlayProfilePointers(
            id = "custom_${System.currentTimeMillis()}",
            name = clean,
            horizontal = OverlayPointerState(enabled = false, x = 0, y = 0),
            vertical = OverlayPointerState(enabled = true, x = 0, y = 0),
            tap = OverlayPointerState(enabled = true, x = 0, y = 0),
        )
        saveBundle(
            context,
            current.copy(
                activeProfileId = newProfile.id,
                profiles = current.profiles + newProfile
            )
        )
        return newProfile
    }

    private fun saveBundle(context: Context, bundle: OverlayPointerBundle) {
        val json = serializeProfiles(bundle.profiles)
        prefs(context).edit()
            .putString(KEY_ACTIVE_PROFILE_ID, bundle.activeProfileId)
            .putBoolean(KEY_POINTERS_LOCKED, bundle.locked)
            .putBoolean(KEY_PANEL_EXPANDED, bundle.panelExpanded)
            .putString(KEY_PROFILES_JSON, json)
            .apply()
        initialized = true
        _bundleFlow.value = bundle
    }

    private fun readBundle(context: Context): OverlayPointerBundle {
        val sp = prefs(context)
        val rawJson = sp.getString(KEY_PROFILES_JSON, null)
        val profiles = if (!rawJson.isNullOrBlank()) {
            deserializeProfiles(rawJson).ifEmpty { defaultProfiles(context) }
        } else {
            defaultProfiles(context)
        }
        val storedActiveId = sp.getString(KEY_ACTIVE_PROFILE_ID, null)
        val validActiveId = if (profiles.any { it.id == storedActiveId }) {
            storedActiveId!!
        } else {
            profiles.first().id
        }
        return OverlayPointerBundle(
            activeProfileId = validActiveId,
            locked = sp.getBoolean(KEY_POINTERS_LOCKED, false),
            panelExpanded = sp.getBoolean(KEY_PANEL_EXPANDED, true),
            profiles = profiles
        )
    }

    private fun defaultBundle(): OverlayPointerBundle {
        val defaults = listOf(
            OverlayProfilePointers(
                id = "indriver",
                name = "inDriver",
                horizontal = OverlayPointerState(enabled = true, x = 0, y = 0),
                vertical = OverlayPointerState(enabled = false, x = 0, y = 0),
                tap = OverlayPointerState(enabled = false, x = 0, y = 0),
            ),
            OverlayProfilePointers(
                id = "movil",
                name = "Móvil",
                horizontal = OverlayPointerState(enabled = false, x = 0, y = 0),
                vertical = OverlayPointerState(enabled = true, x = 0, y = 0),
                tap = OverlayPointerState(enabled = true, x = 0, y = 0),
            ),
            OverlayProfilePointers(
                id = "taxsur",
                name = "Taxsur",
                horizontal = OverlayPointerState(enabled = false, x = 0, y = 0),
                vertical = OverlayPointerState(enabled = true, x = 0, y = 0),
                tap = OverlayPointerState(enabled = true, x = 0, y = 0),
            ),
            OverlayProfilePointers(
                id = "sivo",
                name = "Sivo",
                horizontal = OverlayPointerState(enabled = false, x = 0, y = 0),
                vertical = OverlayPointerState(enabled = true, x = 0, y = 0),
                tap = OverlayPointerState(enabled = true, x = 0, y = 0),
            ),
            OverlayProfilePointers(
                id = "pemil",
                name = "Pemil",
                horizontal = OverlayPointerState(enabled = false, x = 0, y = 0),
                vertical = OverlayPointerState(enabled = false, x = 0, y = 0),
                tap = OverlayPointerState(enabled = true, x = 0, y = 0),
            ),
        )
        return OverlayPointerBundle(
            activeProfileId = "indriver",
            locked = false,
            panelExpanded = true,
            profiles = defaults
        )
    }

    private fun defaultProfiles(context: Context): List<OverlayProfilePointers> {
        val legacy = BotConfig.getSettings(context)
        val base = defaultBundle().profiles
        if (legacy.swipePointerX > 0 || legacy.swipePointerY > 0) {
            return base.map { profile ->
                if (profile.id == "indriver") {
                    profile.copy(
                        horizontal = OverlayPointerState(
                            enabled = legacy.swipePointerEnabled,
                            x = legacy.swipePointerX,
                            y = legacy.swipePointerY
                        )
                    )
                } else {
                    profile
                }
            }
        }
        return base
    }

    internal fun serializeProfiles(profiles: List<OverlayProfilePointers>): String {
        val arr = JSONArray()
        for (p in profiles) {
            val obj = JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("h_en", p.horizontal.enabled)
                put("h_x", p.horizontal.x)
                put("h_y", p.horizontal.y)
                put("v_en", p.vertical.enabled)
                put("v_x", p.vertical.x)
                put("v_y", p.vertical.y)
                put("t_en", p.tap.enabled)
                put("t_x", p.tap.x)
                put("t_y", p.tap.y)
                put("h_dir", p.horizontalDir.storageValue)
                put("v_dir", p.verticalDir.storageValue)
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    internal fun deserializeProfiles(rawJson: String): List<OverlayProfilePointers> {
        return runCatching {
            val arr = JSONArray(rawJson)
            val list = ArrayList<OverlayProfilePointers>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim()
                if (id.isEmpty() || name.isEmpty()) continue
                list.add(
                    OverlayProfilePointers(
                        id = id,
                        name = name,
                        horizontal = OverlayPointerState(
                            enabled = obj.optBoolean("h_en", false),
                            x = obj.optInt("h_x", 0).coerceAtLeast(0),
                            y = obj.optInt("h_y", 0).coerceAtLeast(0)
                        ),
                        vertical = OverlayPointerState(
                            enabled = obj.optBoolean("v_en", false),
                            x = obj.optInt("v_x", 0).coerceAtLeast(0),
                            y = obj.optInt("v_y", 0).coerceAtLeast(0)
                        ),
                        tap = OverlayPointerState(
                            enabled = obj.optBoolean("t_en", false),
                            x = obj.optInt("t_x", 0).coerceAtLeast(0),
                            y = obj.optInt("t_y", 0).coerceAtLeast(0)
                        ),
                        horizontalDir = HorizontalSwipeDir.fromStorage(obj.optString("h_dir")),
                        verticalDir = VerticalSwipeDir.fromStorage(obj.optString("v_dir")),
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }
}
