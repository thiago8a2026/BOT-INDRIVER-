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

data class OverlayPointerBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(1)
    val height: Int get() = (bottom - top).coerceAtLeast(1)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun contains(px: Int, py: Int): Boolean =
        px in left..right && py in top..bottom

    fun clampPoint(px: Float, py: Float, insetPx: Int = 4): Pair<Float, Float> {
        val safeInsetX = insetPx.coerceAtMost((width / 4).coerceAtLeast(0))
        val safeInsetY = insetPx.coerceAtMost((height / 4).coerceAtLeast(0))
        val minX = (left + safeInsetX).toFloat()
        val maxX = (right - safeInsetX).toFloat().coerceAtLeast(minX)
        val minY = (top + safeInsetY).toFloat()
        val maxY = (bottom - safeInsetY).toFloat().coerceAtLeast(minY)
        return px.coerceIn(minX, maxX) to py.coerceIn(minY, maxY)
    }

    fun isPointSafe(
        px: Float,
        py: Float,
        excludedRects: List<OverlayPointerBounds>,
        marginPx: Int = 8,
    ): Boolean {
        if (!px.isFinite() || !py.isFinite()) return false
        if (px < left.toFloat() || px > right.toFloat() || py < top.toFloat() || py > bottom.toFloat()) {
            return false
        }
        for (excl in excludedRects) {
            if (px >= (excl.left - marginPx) &&
                px <= (excl.right + marginPx) &&
                py >= (excl.top - marginPx) &&
                py <= (excl.bottom + marginPx)
            ) {
                return false
            }
        }
        return true
    }

    fun samplePoint(attemptIndex: Int = 0, hintY: Float? = null, insetPx: Int = 4): Pair<Float, Float> {
        val clampedHintY = hintY
            ?.takeIf { it.isFinite() && it >= top.toFloat() && it <= bottom.toFloat() }
        val (rx, ry) = when (attemptIndex % 5) {
            0 -> 0.50f to null
            1 -> 0.72f to 0.50f
            2 -> 0.28f to 0.50f
            3 -> 0.50f to 0.30f
            else -> 0.50f to 0.72f
        }
        val rawX = left + width * rx
        val rawY = when {
            ry == null && clampedHintY != null -> clampedHintY
            ry != null -> top + height * ry
            else -> top + height * 0.50f
        }
        return clampPoint(rawX, rawY, insetPx)
    }

    fun sampleSafePoint(
        attemptIndex: Int = 0,
        hintY: Float? = null,
        excludedRects: List<OverlayPointerBounds> = emptyList(),
        marginPx: Int = 8,
        insetPx: Int = 4,
    ): Pair<Float, Float>? {
        if (excludedRects.isEmpty()) {
            return samplePoint(attemptIndex = attemptIndex, hintY = hintY, insetPx = insetPx)
        }
        val safeInsetX = insetPx.coerceAtMost((width / 4).coerceAtLeast(0))
        val safeInsetY = insetPx.coerceAtMost((height / 4).coerceAtLeast(0))
        val minX = (left + safeInsetX).toFloat()
        val maxX = (right - safeInsetX).toFloat().coerceAtLeast(minX)
        val minY = (top + safeInsetY).toFloat()
        val maxY = (bottom - safeInsetY).toFloat().coerceAtLeast(minY)

        val candidates = ArrayList<Pair<Float, Float>>(64)
        for (idx in 0..4) {
            candidates.add(samplePoint(attemptIndex = idx, hintY = hintY, insetPx = insetPx))
        }
        val clampedHintY = hintY?.takeIf { it.isFinite() && it in minY..maxY }
        if (clampedHintY != null) {
            for (rx in floatArrayOf(0.65f, 0.80f, 0.35f, 0.88f, 0.20f)) {
                candidates.add(clampPoint(left + width * rx, clampedHintY, insetPx))
            }
        }

        val steps = 6
        val anchorY = clampedHintY ?: ((minY + maxY) / 2f)
        val anchorX = left + width * 0.62f
        val grid = ArrayList<Pair<Float, Float>>((steps + 1) * (steps + 1))
        for (gx in 0..steps) {
            val x = minX + (maxX - minX) * (gx / steps.toFloat())
            for (gy in 0..steps) {
                val y = minY + (maxY - minY) * (gy / steps.toFloat())
                grid.add(x to y)
            }
        }
        grid.sortBy { (x, y) ->
            kotlin.math.abs(y - anchorY) * 2.0f + kotlin.math.abs(x - anchorX)
        }
        candidates.addAll(grid)

        val safePoints = ArrayList<Pair<Float, Float>>(candidates.size)
        for ((px, py) in candidates) {
            if (!isPointSafe(px, py, excludedRects, marginPx)) continue
            val duplicate = safePoints.any { (sx, sy) ->
                kotlin.math.abs(sx - px) < 6f && kotlin.math.abs(sy - py) < 6f
            }
            if (!duplicate) {
                safePoints.add(px to py)
            }
        }
        if (safePoints.isEmpty()) return null
        return safePoints[attemptIndex.coerceAtLeast(0) % safePoints.size]
    }
}

data class OverlayPointerState(
    val enabled: Boolean,
    val x: Int,
    val y: Int,
    val width: Int = 0,
    val height: Int = 0,
) {
    fun resolvedBounds(
        defaultWidth: Int,
        defaultHeight: Int,
        defaultCenterX: Int,
        defaultCenterY: Int,
        screenWidth: Int = Int.MAX_VALUE,
        screenHeight: Int = Int.MAX_VALUE,
    ): OverlayPointerBounds {
        val w = (if (width > 0) width else defaultWidth).coerceAtLeast(48).coerceAtMost(screenWidth)
        val h = (if (height > 0) height else defaultHeight).coerceAtLeast(48).coerceAtMost(screenHeight)
        val maxLeft = (screenWidth - w).coerceAtLeast(0)
        val maxTop = (screenHeight - h).coerceAtLeast(0)
        val rawLeft: Int
        val rawTop: Int
        if (width > 0 && height > 0) {
            rawLeft = x
            rawTop = y
        } else if (x > 0 || y > 0) {
            val cx = if (x > 0) x else defaultCenterX
            val cy = if (y > 0) y else defaultCenterY
            rawLeft = cx - w / 2
            rawTop = cy - h / 2
        } else {
            rawLeft = defaultCenterX - w / 2
            rawTop = defaultCenterY - h / 2
        }
        val l = rawLeft.coerceIn(0, maxLeft)
        val t = rawTop.coerceIn(0, maxTop)
        return OverlayPointerBounds(left = l, top = t, right = l + w, bottom = t + h)
    }
}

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

    fun selectProfile(
        context: Context,
        profileId: String,
        syncBotConfig: Boolean = true,
    ) {
        val current = getBundle(context)
        if (current.profiles.none { it.id == profileId }) return
        if (current.activeProfileId != profileId) {
            saveBundle(context, current.copy(activeProfileId = profileId))
        }
        if (syncBotConfig) {
            BotConfig.setActiveProfileId(context, profileId, syncOverlay = false)
        }
    }

    fun defaultPointerCenter(
        kind: OverlayPointerKind,
        profileId: String,
        screenWidth: Int,
        screenHeight: Int,
    ): Pair<Int, Int> {
        return when (kind) {
            OverlayPointerKind.HORIZONTAL -> (screenWidth * 0.86f).toInt() to (screenHeight * 0.84f).toInt()
            OverlayPointerKind.VERTICAL -> (screenWidth * 0.78f).toInt() to (screenHeight * 0.54f).toInt()
            OverlayPointerKind.TAP -> when (profileId) {
                BotConfig.PROFILE_INDRIVER -> (screenWidth * 0.86f).toInt() to (screenHeight * 0.84f).toInt()
                BotConfig.PROFILE_PEMIL -> (screenWidth * 0.50f).toInt() to (screenHeight * 0.56f).toInt()
                else -> (screenWidth * 0.50f).toInt() to (screenHeight * 0.77f).toInt()
            }
        }
    }

    fun defaultPointerFrameSize(
        kind: OverlayPointerKind,
        profileId: String,
        density: Float,
        screenWidth: Int,
        screenHeight: Int,
    ): Pair<Int, Int> {
        return when (kind) {
            OverlayPointerKind.HORIZONTAL -> (84f * density).toInt().coerceAtLeast(48) to (52f * density).toInt().coerceAtLeast(48)
            OverlayPointerKind.VERTICAL -> (54f * density).toInt().coerceAtLeast(48) to (84f * density).toInt().coerceAtLeast(48)
            OverlayPointerKind.TAP -> if (profileId == BotConfig.PROFILE_PEMIL) {
                (screenWidth * 0.74f).toInt().coerceAtLeast(180) to (screenHeight * 0.32f).toInt().coerceAtLeast(180)
            } else {
                (88f * density).toInt().coerceAtLeast(48) to (64f * density).toInt().coerceAtLeast(48)
            }
        }
    }

    fun resolveProfilePointerBounds(
        profile: OverlayProfilePointers,
        kind: OverlayPointerKind,
        density: Float,
        screenWidth: Int,
        screenHeight: Int,
    ): OverlayPointerBounds {
        val (defW, defH) = defaultPointerFrameSize(kind, profile.id, density, screenWidth, screenHeight)
        val (defX, defY) = defaultPointerCenter(kind, profile.id, screenWidth, screenHeight)
        return profile.pointerFor(kind).resolvedBounds(
            defaultWidth = defW,
            defaultHeight = defH,
            defaultCenterX = defX,
            defaultCenterY = defY,
            screenWidth = screenWidth,
            screenHeight = screenHeight
        )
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
        if (current.activeProfileId == BotConfig.PROFILE_MOVIL) return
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

    fun savePointerBounds(
        context: Context,
        kind: OverlayPointerKind,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
    ) {
        val safeLeft = left.coerceAtLeast(0)
        val safeTop = top.coerceAtLeast(0)
        val safeWidth = width.coerceAtLeast(48)
        val safeHeight = height.coerceAtLeast(48)
        val current = getBundle(context)
        val active = current.activeProfile
        if (active.id == BotConfig.PROFILE_MOVIL) return
        val existing = active.pointerFor(kind)
        if (existing.x == safeLeft &&
            existing.y == safeTop &&
            existing.width == safeWidth &&
            existing.height == safeHeight
        ) {
            return
        }

        val updatedProfiles = current.profiles.map { profile ->
            if (profile.id == active.id) {
                profile.withPointer(
                    kind,
                    existing.copy(x = safeLeft, y = safeTop, width = safeWidth, height = safeHeight)
                )
            } else {
                profile
            }
        }
        saveBundle(context, current.copy(profiles = updatedProfiles))
        if (active.id == "indriver" && kind == OverlayPointerKind.HORIZONTAL) {
            BotConfig.saveSwipePointerCoords(context, safeLeft + safeWidth / 2, safeTop + safeHeight / 2)
        }
    }

    fun savePointerCoords(context: Context, kind: OverlayPointerKind, x: Int, y: Int) {
        val safeX = x.coerceAtLeast(1)
        val safeY = y.coerceAtLeast(1)
        val current = getBundle(context)
        val active = current.activeProfile
        if (active.id == BotConfig.PROFILE_MOVIL) return
        val existing = active.pointerFor(kind)
        if (existing.width > 0 && existing.height > 0) {
            savePointerBounds(
                context = context,
                kind = kind,
                left = (safeX - existing.width / 2).coerceAtLeast(0),
                top = (safeY - existing.height / 2).coerceAtLeast(0),
                width = existing.width,
                height = existing.height
            )
            return
        }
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
        val sanitizedProfiles = profiles.map { profile ->
            if (profile.id == BotConfig.PROFILE_MOVIL) {
                profile.copy(
                    horizontal = profile.horizontal.copy(enabled = false),
                    vertical = profile.vertical.copy(enabled = false),
                    tap = profile.tap.copy(enabled = false),
                )
            } else {
                profile
            }
        }
        val storedActiveId = sp.getString(KEY_ACTIVE_PROFILE_ID, null)
        val validActiveId = if (sanitizedProfiles.any { it.id == storedActiveId }) {
            storedActiveId!!
        } else {
            sanitizedProfiles.first().id
        }
        return OverlayPointerBundle(
            activeProfileId = validActiveId,
            locked = sp.getBoolean(KEY_POINTERS_LOCKED, false),
            panelExpanded = sp.getBoolean(KEY_PANEL_EXPANDED, true),
            profiles = sanitizedProfiles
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
                vertical = OverlayPointerState(enabled = false, x = 0, y = 0),
                tap = OverlayPointerState(enabled = false, x = 0, y = 0),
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
                put("h_w", p.horizontal.width)
                put("h_h", p.horizontal.height)
                put("v_en", p.vertical.enabled)
                put("v_x", p.vertical.x)
                put("v_y", p.vertical.y)
                put("v_w", p.vertical.width)
                put("v_h", p.vertical.height)
                put("t_en", p.tap.enabled)
                put("t_x", p.tap.x)
                put("t_y", p.tap.y)
                put("t_w", p.tap.width)
                put("t_h", p.tap.height)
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
                            y = obj.optInt("h_y", 0).coerceAtLeast(0),
                            width = obj.optInt("h_w", 0).coerceAtLeast(0),
                            height = obj.optInt("h_h", 0).coerceAtLeast(0)
                        ),
                        vertical = OverlayPointerState(
                            enabled = obj.optBoolean("v_en", false),
                            x = obj.optInt("v_x", 0).coerceAtLeast(0),
                            y = obj.optInt("v_y", 0).coerceAtLeast(0),
                            width = obj.optInt("v_w", 0).coerceAtLeast(0),
                            height = obj.optInt("v_h", 0).coerceAtLeast(0)
                        ),
                        tap = OverlayPointerState(
                            enabled = obj.optBoolean("t_en", false),
                            x = obj.optInt("t_x", 0).coerceAtLeast(0),
                            y = obj.optInt("t_y", 0).coerceAtLeast(0),
                            width = obj.optInt("t_w", 0).coerceAtLeast(0),
                            height = obj.optInt("t_h", 0).coerceAtLeast(0)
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
