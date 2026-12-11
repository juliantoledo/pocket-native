package io.github.pocketnative.xr

import android.content.Context
import android.content.SharedPreferences
import java.io.File

class XrSettings(private val context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("xr_spatial_settings", Context.MODE_PRIVATE)

    private fun spatialOffMarker(): File =
        File(File(context.filesDir, "config"), "xr-spatial-off")

    var xrSpatialMode: Boolean
        get() = !spatialOffMarker().exists() && XrDeviceUtil.hasSpatialApi(context)
        set(value) {
            val marker = spatialOffMarker()
            if (value) {
                marker.delete()
            } else {
                marker.parentFile?.mkdirs()
                runCatching { marker.createNewFile() }
            }
        }

    var xrStereoEnabled: Boolean
        get() = prefs.getBoolean("xr_stereo_enabled", true)
        set(value) {
            prefs.edit().putBoolean("xr_stereo_enabled", value).apply()
        }

    var xrStereoDepth: Int
        get() = prefs.getInt("xr_stereo_depth", 50).coerceIn(0, 100)
        set(value) {
            prefs.edit().putInt("xr_stereo_depth", value.coerceIn(0, 100)).apply()
        }

    var xrQualityDefaultsApplied: Boolean
        get() = prefs.getBoolean("xr_quality_defaults_applied", false)
        set(value) {
            prefs.edit().putBoolean("xr_quality_defaults_applied", value).apply()
        }

    var xrLayoutPreset: Int
        get() = prefs.getInt("xr_layout_preset", 0)
        set(value) {
            prefs.edit().putInt("xr_layout_preset", value).apply()
        }

    var xrPassthroughMode: Int
        get() = prefs.getInt("xr_passthrough_mode", 0)
        set(value) {
            prefs.edit().putInt("xr_passthrough_mode", value).apply()
        }

    var xrHasCustomTopLayout: Boolean
        get() = prefs.getBoolean("xr_has_custom_top_layout", false)
        set(value) {
            prefs.edit().putBoolean("xr_has_custom_top_layout", value).apply()
        }

    var xrHasCustomBottomLayout: Boolean
        get() = prefs.getBoolean("xr_has_custom_bottom_layout", false)
        set(value) {
            prefs.edit().putBoolean("xr_has_custom_bottom_layout", value).apply()
        }

    fun saveXrPose(
        prefix: String,
        x: Float,
        y: Float,
        z: Float,
        qx: Float,
        qy: Float,
        qz: Float,
        qw: Float,
        width: Float
    ) {
        prefs.edit()
            .putFloat("${prefix}_x", x)
            .putFloat("${prefix}_y", y)
            .putFloat("${prefix}_z", z)
            .putFloat("${prefix}_qx", qx)
            .putFloat("${prefix}_qy", qy)
            .putFloat("${prefix}_qz", qz)
            .putFloat("${prefix}_qw", qw)
            .putFloat("${prefix}_w", width)
            .apply()
    }

    fun loadXrPose(prefix: String): FloatArray? {
        if (!prefs.contains("${prefix}_w")) return null
        return floatArrayOf(
            prefs.getFloat("${prefix}_x", 0f),
            prefs.getFloat("${prefix}_y", 0f),
            prefs.getFloat("${prefix}_z", 0f),
            prefs.getFloat("${prefix}_qx", 0f),
            prefs.getFloat("${prefix}_qy", 0f),
            prefs.getFloat("${prefix}_qz", 0f),
            prefs.getFloat("${prefix}_qw", 1f),
            prefs.getFloat("${prefix}_w", 0.68f)
        )
    }

    fun clearXrCustomLayouts() {
        xrHasCustomTopLayout = false
        xrHasCustomBottomLayout = false
    }

    fun getGameXrDepth(gameKey: String): Int? =
        if (prefs.contains("xr_game_depth_$gameKey")) {
            prefs.getInt("xr_game_depth_$gameKey", 50).coerceIn(0, 100)
        } else {
            null
        }

    fun setGameXrDepth(gameKey: String, depth: Int) {
        prefs.edit().putInt("xr_game_depth_$gameKey", depth.coerceIn(0, 100)).apply()
    }

    fun getGameXrResolutionQuarters(gameKey: String): Int? =
        if (prefs.contains("xr_game_res_q_$gameKey")) {
            prefs.getInt("xr_game_res_q_$gameKey", 12).coerceIn(4, 16)
        } else {
            null
        }

    fun setGameXrResolutionQuarters(gameKey: String, quarters: Int) {
        prefs.edit().putInt("xr_game_res_q_$gameKey", quarters.coerceIn(4, 16)).apply()
    }
}
