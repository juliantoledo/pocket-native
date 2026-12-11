package io.github.pocketnative.xr

import android.content.Context

object XrDeviceUtil {
    private const val FEATURE_XR_API_SPATIAL = "android.software.xr.api.spatial"
    private const val FEATURE_XR_API_OPENXR = "android.software.xr.api.openxr"

    @JvmStatic
    fun hasSpatialApi(context: Context): Boolean =
        context.packageManager.hasSystemFeature(FEATURE_XR_API_SPATIAL)

    @JvmStatic
    fun isAndroidXr(context: Context): Boolean =
        hasSpatialApi(context) || context.packageManager.hasSystemFeature(FEATURE_XR_API_OPENXR)
}
