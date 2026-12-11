package io.github.pocketnative.xr

import android.view.Surface

object XrBridge {
    init {
        System.loadLibrary("pocketnative")
    }

    @JvmStatic
    external fun setXrDevice(isXr: Boolean)

    @JvmStatic
    external fun setSpatialActive(active: Boolean)

    @JvmStatic
    external fun setStereoEnabled(enabled: Boolean)

    @JvmStatic
    external fun setStereoDepth(depthPercent: Int)

    @JvmStatic
    external fun setResolutionQuarters(quarters: Int)

    @JvmStatic
    external fun getResolutionQuarters(): Int

    @JvmStatic
    external fun toggleMenu()

    @JvmStatic
    external fun requestPresent()

    @JvmStatic
    external fun isRunning(): Boolean

    @JvmStatic
    external fun getRunningTitleId(): Long

    @JvmStatic
    external fun getPerfStats(): IntArray

    @JvmStatic
    external fun setPrimarySurface(surface: Surface?)

    @JvmStatic
    external fun setSecondarySurface(surface: Surface?)

    @JvmStatic
    external fun onSecondaryTouch(
        pressed: Boolean,
        x: Float,
        y: Float,
        width: Int,
        height: Int
    )

    @JvmStatic
    external fun onKeyEvent(keyCode: Int, action: Int): Boolean

    @JvmStatic
    external fun onJoystickEvent(
        x: Float,
        y: Float,
        rx: Float,
        ry: Float,
        hatX: Float,
        hatY: Float,
        lTrigger: Float,
        rTrigger: Float
    )
}
