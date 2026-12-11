package io.github.pocketnative.xr

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionCreateSuccess
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.FloatSize3d
import androidx.xr.runtime.math.IntSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.EntityMoveListener
import androidx.xr.scenecore.ExperimentalSurfaceEntityPixelDimensionsApi
import androidx.xr.scenecore.MovableComponent
import androidx.xr.scenecore.PanelEntity
import androidx.xr.scenecore.ResizableComponent
import androidx.xr.scenecore.ResizeEvent
import androidx.xr.scenecore.SpatialCapability
import androidx.xr.scenecore.SpatialEnvironment
import androidx.xr.scenecore.SurfaceEntity
import androidx.xr.scenecore.scene
import io.github.pocketnative.Game
import java.util.function.Consumer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Manages native Android XR spatial presentation for Pocket Native:
 * - Full Space stereoscopic 3D top 3DS screen via Jetpack XR [SurfaceEntity] (Side-by-Side)
 * - Interactive 2D bottom 3DS touchscreen + quick XR control strip via [PanelEntity]
 * - Clean transitions between Full Space (spatial dual-panel) and Home Space (2D panel)
 */
class XrSpatialEmulationManager(private val activity: Game) {

    private val settings = XrSettings(activity)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var session: Session? = null
    private var xrRootEntity: Entity? = null
    private var topSurfaceEntity: SurfaceEntity? = null
    private var bottomPanelEntity: PanelEntity? = null
    private var bottomSurfaceView: SurfaceView? = null
    private var primaryControlBar: LinearLayout? = null
    private var toolsTray: LinearLayout? = null
    private var collapsedPill: Button? = null
    private var stereoToggleButton: Button? = null
    private var resolutionButton: Button? = null
    private var depthLabel: TextView? = null
    private var fpsLabel: TextView? = null
    private var layoutButton: Button? = null
    private var dimmerButton: Button? = null
    private var quickBar2d: PopupWindow? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private var fpsUpdater: Runnable? = null
    private var idleDimRunnable: Runnable? = null

    private var currentTopWidthM: Float = TOP_DEFAULT_SIZE_M.width
    private var currentBottomWidthM: Float = BOTTOM_DEFAULT_SIZE_M.width
    private var toolsTrayVisible = false
    private var stripCollapsed = false
    private var perGameProfileApplied = false
    private var emulationStarted = false
    private var menuVisible = false

    private enum class SpaceTarget {
        NONE,
        FULL,
        HOME
    }

    private var pendingSpaceTarget = SpaceTarget.NONE

    @Volatile
    var isSpatialModeActive: Boolean = false
        private set

    private val capabilitiesListener = Consumer<Set<SpatialCapability>> { _ ->
        activity.runOnUiThread {
            evaluateSpatialState()
        }
    }

    private val boundsChangedListener = Consumer<FloatSize3d> { bounds ->
        activity.runOnUiThread {
            Log.i(TAG, "ActivitySpace bounds changed: ${bounds.width}x${bounds.height}x${bounds.depth}")
            evaluateSpatialState()
        }
    }

    private fun isFullSpaceReady(xrSession: Session): Boolean {
        val caps = xrSession.scene.spatialCapabilities
        val hasCaps = caps.contains(SpatialCapability.SPATIAL_3D_CONTENT) &&
            caps.contains(SpatialCapability.SPATIAL_UI)
        val bounds = xrSession.scene.activitySpace.bounds
        return hasCaps && bounds.width.isInfinite() && bounds.height.isInfinite()
    }

    private fun evaluateSpatialState() {
        val xrSession = session ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val fullSpaceReady = isFullSpaceReady(xrSession)
        Log.i(
            TAG,
            "evaluateSpatialState: fullSpaceReady=$fullSpaceReady, " +
                "active=$isSpatialModeActive, pending=$pendingSpaceTarget, " +
                "pref=${settings.xrSpatialMode}"
        )
        if (fullSpaceReady) {
            if (pendingSpaceTarget == SpaceTarget.HOME) {
                return
            }
            pendingSpaceTarget = SpaceTarget.NONE
            settings.xrSpatialMode = true
            if (!isSpatialModeActive) {
                activateSpatialEntities()
            }
        } else {
            if (pendingSpaceTarget == SpaceTarget.FULL) {
                return
            }
            pendingSpaceTarget = SpaceTarget.NONE
            settings.xrSpatialMode = false
            if (isSpatialModeActive) {
                deactivateSpatialEntities()
            } else {
                update2dQuickBarVisibility()
            }
        }
    }

    fun initialize() {
        if (!XrDeviceUtil.hasSpatialApi(activity)) return
        applyInitialXrQualityDefaults()
        scope.launch {
            try {
                when (
                    val result = Session.create(
                        context = activity,
                        coroutineContext = Dispatchers.Main,
                        lifecycleOwner = activity
                    )
                ) {
                    is SessionCreateSuccess -> {
                        if (activity.isFinishing || activity.isDestroyed) return@launch
                        val xrSession = result.session
                        session = xrSession
                        xrSession.scene.addSpatialCapabilitiesChangedListener(capabilitiesListener)
                        xrSession.scene.activitySpace.addBoundsChangedListener(boundsChangedListener)
                        xrSession.scene.setSpaceChangedListener { event ->
                            activity.runOnUiThread {
                                xrRootEntity?.setPose(event.recommendedPose)
                                xrRootEntity?.setScale(event.recommendedScale)
                            }
                        }
                        Log.i(TAG, "Jetpack XR Session initialized")
                        if (settings.xrSpatialMode) {
                            requestSpatialMode()
                        } else if (isFullSpaceReady(xrSession)) {
                            exitSpatialMode()
                        } else {
                            update2dQuickBarVisibility()
                        }
                    }

                    else -> {
                        Log.w(TAG, "Failed to create XR Session: $result")
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Jetpack XR unavailable: ${t.message}")
                session = null
            }
        }
    }

    fun isAvailable(): Boolean = session != null

    fun requestSpatialMode() {
        val xrSession = session ?: return
        settings.xrSpatialMode = true
        pendingSpaceTarget = SpaceTarget.FULL
        try {
            if (isFullSpaceReady(xrSession)) {
                pendingSpaceTarget = SpaceTarget.NONE
                if (!isSpatialModeActive) {
                    activateSpatialEntities()
                }
            } else {
                xrSession.scene.requestFullSpace()
            }
        } catch (t: Throwable) {
            pendingSpaceTarget = SpaceTarget.NONE
            Log.e(TAG, "Failed to enter Full Space: ${t.message}")
        }
    }

    fun exitSpatialMode() {
        settings.xrSpatialMode = false
        pendingSpaceTarget = SpaceTarget.HOME
        deactivateSpatialEntities()
        try {
            val xrSession = session
            if (xrSession != null && isFullSpaceReady(xrSession)) {
                xrSession.scene.requestHomeSpace()
            } else {
                pendingSpaceTarget = SpaceTarget.NONE
            }
        } catch (t: Throwable) {
            pendingSpaceTarget = SpaceTarget.NONE
            Log.w(TAG, "Failed to request Home Space: ${t.message}")
        }
        update2dQuickBarVisibility()
    }

    fun toggleSpatialMode() {
        if (isSpatialModeActive) {
            exitSpatialMode()
        } else {
            requestSpatialMode()
        }
    }

    fun onEmulationStarted() {
        emulationStarted = true
        applyPerGameXrProfile()
        if (isSpatialModeActive) {
            updateMainPanelVisibility()
            XrBridge.requestPresent()
        } else {
            update2dQuickBarVisibility()
        }
    }

    fun onMenuVisibilityChanged(visible: Boolean) {
        menuVisible = visible
        if (isSpatialModeActive) {
            XrBridge.requestPresent()
        }
    }

    fun onDestroy() {
        dismiss2dQuickBar()
        scope.cancel()
        try {
            session?.scene?.removeSpatialCapabilitiesChangedListener(capabilitiesListener)
            session?.scene?.activitySpace?.removeBoundsChangedListener(boundsChangedListener)
            session?.scene?.clearSpaceChangedListener()
        } catch (_: Throwable) {
        }
        deactivateSpatialEntities()
        session = null
    }

    @OptIn(ExperimentalSurfaceEntityPixelDimensionsApi::class)
    private fun activateSpatialEntities() {
        val xrSession = session ?: return
        if (isSpatialModeActive) return

        Log.i(TAG, "Activating stereo 3D top screen + dual spatial bottom panel")
        isSpatialModeActive = true
        pendingSpaceTarget = SpaceTarget.NONE
        dismiss2dQuickBar()

        val stereoEnabled = settings.xrStereoEnabled
        val depth = settings.xrStereoDepth
        XrBridge.setSpatialActive(true)
        XrBridge.setStereoDepth(depth)
        XrBridge.setStereoEnabled(stereoEnabled)

        val mainPanelPose = runCatching { xrSession.scene.mainPanelEntity.getPose() }
            .getOrDefault(Pose.Identity)
        val rootEntity = Entity.create(
            session = xrSession,
            name = "PocketNativeXrRoot",
            pose = mainPanelPose,
            parent = xrSession.scene.activitySpace
        )
        xrRootEntity = rootEntity
        runCatching { xrSession.scene.keyEntity = rootEntity }
        Log.i(TAG, "Root entity created under activitySpace at mainPanelPose=$mainPanelPose")

        val topStereoMode = if (stereoEnabled) {
            SurfaceEntity.StereoMode.SIDE_BY_SIDE
        } else {
            SurfaceEntity.StereoMode.MONO
        }
        val (initialTopPose, initialTopWidth) = resolveInitialTopLayout()
        currentTopWidthM = initialTopWidth
        val initialTopSize = FloatSize2d(initialTopWidth, initialTopWidth / TOP_ASPECT_RATIO)
        val topPixels = computeTopPixelDimensions(stereoEnabled, currentTopWidthM)

        val topEntity = try {
            SurfaceEntity.create(
                session = xrSession,
                pose = initialTopPose,
                shape = SurfaceEntity.Shape.Quad(initialTopSize),
                stereoMode = topStereoMode,
                superSampling = SurfaceEntity.SuperSampling.PENTAGON,
                parent = rootEntity
            ).apply {
                setSurfacePixelDimensions(topPixels)
                edgeFeatheringParams = SurfaceEntity.EdgeFeatheringParams.RectangleFeather(
                    EDGE_FEATHER_LR,
                    EDGE_FEATHER_TB
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to create top SurfaceEntity: ${t.message}")
            isSpatialModeActive = false
            rootEntity.parent = null
            xrRootEntity = null
            XrBridge.setStereoEnabled(false)
            XrBridge.setSpatialActive(false)
            return
        }
        topSurfaceEntity = topEntity
        Log.i(
            TAG,
            "Top SurfaceEntity created: size=${initialTopSize.width}x${initialTopSize.height}m, " +
                "pixels=${topPixels.width}x${topPixels.height}, stereo=$topStereoMode"
        )

        attachTopEntityComponents(xrSession, topEntity, initialTopSize)

        val (initialBottomPose, initialBottomWidth) = resolveInitialBottomLayout()
        currentBottomWidthM = initialBottomWidth
        val initialBottomSize =
            FloatSize2d(initialBottomWidth, initialBottomWidth / BOTTOM_PANEL_ASPECT_RATIO)
        val bottomView = createBottomPanelView(activity)
        try {
            val bottomEntity = PanelEntity.create(
                session = xrSession,
                view = bottomView,
                pixelDimensions = IntSize2d(BOTTOM_WIDTH_PX, BOTTOM_TOTAL_HEIGHT_PX),
                name = "PocketNativeBottomScreen",
                pose = initialBottomPose,
                parent = rootEntity
            ).apply {
                size = initialBottomSize
                cornerRadius = 0.02f
            }
            bottomPanelEntity = bottomEntity
            attachBottomEntityComponents(xrSession, bottomEntity, initialBottomSize)
            Log.i(
                TAG,
                "Bottom PanelEntity created: size=${initialBottomSize.width}x${initialBottomSize.height}m"
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to create bottom PanelEntity: ${t.message}")
        }

        applyPassthroughMode(settings.xrPassthroughMode)
        XrBridge.setPrimarySurface(topEntity.getSurface())

        if (emulationStarted) {
            applyPerGameXrProfile()
        }
        updateMainPanelVisibility()
        startFpsMonitor()
        resetIdleDimTimer()
    }

    private fun deactivateSpatialEntities() {
        if (!isSpatialModeActive && topSurfaceEntity == null && bottomPanelEntity == null) {
            return
        }
        Log.i(TAG, "Deactivating XR spatial entities")
        isSpatialModeActive = false
        stopFpsMonitor()
        cancelIdleDimTimer()
        toolsTrayVisible = false
        stripCollapsed = false

        val oldBottomEntity = bottomPanelEntity
        val oldTopEntity = topSurfaceEntity
        val oldRootEntity = xrRootEntity
        bottomPanelEntity = null
        topSurfaceEntity = null
        xrRootEntity = null
        bottomSurfaceView = null
        primaryControlBar = null
        toolsTray = null
        collapsedPill = null
        stereoToggleButton = null
        resolutionButton = null
        depthLabel = null
        fpsLabel = null
        layoutButton = null
        dimmerButton = null

        runCatching {
            session?.scene?.spatialEnvironment?.preferredPassthroughOpacity =
                SpatialEnvironment.NO_PASSTHROUGH_OPACITY_PREFERENCE
        }

        try {
            session?.scene?.mainPanelEntity?.apply {
                setScale(1.0f)
                setEnabled(true)
            }
        } catch (_: Throwable) {
        }

        XrBridge.setStereoEnabled(false)
        XrBridge.setSpatialActive(false)
        XrBridge.setSecondarySurface(null)
        XrBridge.setPrimarySurface(null)

        runCatching { oldBottomEntity?.parent = null }
        runCatching { oldTopEntity?.parent = null }
        runCatching { oldRootEntity?.parent = null }
        activity.window?.decorView?.postDelayed({
            oldBottomEntity.hashCode()
            oldTopEntity.hashCode()
            oldRootEntity.hashCode()
        }, 250L)
    }

    private fun attachTopEntityComponents(
        xrSession: Session,
        entity: SurfaceEntity,
        initialSize: FloatSize2d
    ) {
        runCatching {
            val movable = MovableComponent.createSystemMovable(xrSession, false)
            movable.addMoveListener(object : EntityMoveListener {
                override fun onMoveEnd(
                    entity: Entity,
                    finalInputRay: Ray,
                    finalPose: Pose,
                    finalScale: Float,
                    updatedParent: Entity?
                ) {
                    persistTopLayout(finalPose, currentTopWidthM)
                }
            })
            entity.addComponent(movable)
        }.onFailure {
            Log.w(TAG, "MovableComponent not attached to top SurfaceEntity: ${it.message}")
        }

        runCatching {
            val resizable = ResizableComponent.create(
                xrSession,
                FloatSize3d(0.40f, 0.24f, 0.0f),
                FloatSize3d(2.40f, 1.44f, 0.0f)
            ) { event ->
                if (event.resizeState == ResizeEvent.ResizeState.ONGOING ||
                    event.resizeState == ResizeEvent.ResizeState.END
                ) {
                    val newWidth = event.newSize.width.coerceIn(0.40f, 2.40f)
                    val newHeight = newWidth / TOP_ASPECT_RATIO
                    currentTopWidthM = newWidth
                    entity.shape = SurfaceEntity.Shape.Quad(FloatSize2d(newWidth, newHeight))
                    if (event.resizeState == ResizeEvent.ResizeState.END) {
                        updateTopSurfaceResolution(entity)
                        persistTopLayout(entity.getPose(), newWidth)
                    }
                }
            }
            resizable.isFixedAspectRatioEnabled = true
            resizable.affordanceSize = FloatSize3d(initialSize.width, initialSize.height, 0.0f)
            entity.addComponent(resizable)
        }.onFailure {
            Log.w(TAG, "ResizableComponent not attached to top SurfaceEntity: ${it.message}")
        }
    }

    private fun attachBottomEntityComponents(
        xrSession: Session,
        entity: PanelEntity,
        initialSize: FloatSize2d
    ) {
        runCatching {
            val movable = MovableComponent.createSystemMovable(xrSession, false)
            movable.addMoveListener(object : EntityMoveListener {
                override fun onMoveEnd(
                    entity: Entity,
                    finalInputRay: Ray,
                    finalPose: Pose,
                    finalScale: Float,
                    updatedParent: Entity?
                ) {
                    persistBottomLayout(finalPose, currentBottomWidthM)
                }
            })
            entity.addComponent(movable)
        }.onFailure {
            Log.w(TAG, "MovableComponent not attached to bottom PanelEntity: ${it.message}")
        }

        runCatching {
            val resizable = ResizableComponent.create(
                xrSession,
                FloatSize3d(0.26f, 0.26f / BOTTOM_PANEL_ASPECT_RATIO, 0.0f),
                FloatSize3d(1.60f, 1.60f / BOTTOM_PANEL_ASPECT_RATIO, 0.0f)
            ) { event ->
                if (event.resizeState == ResizeEvent.ResizeState.ONGOING ||
                    event.resizeState == ResizeEvent.ResizeState.END
                ) {
                    val newWidth = event.newSize.width.coerceIn(0.26f, 1.60f)
                    val newHeight = newWidth / BOTTOM_PANEL_ASPECT_RATIO
                    currentBottomWidthM = newWidth
                    entity.size = FloatSize2d(newWidth, newHeight)
                    if (event.resizeState == ResizeEvent.ResizeState.END) {
                        persistBottomLayout(entity.getPose(), newWidth)
                    }
                }
            }
            resizable.isFixedAspectRatioEnabled = true
            resizable.affordanceSize = FloatSize3d(initialSize.width, initialSize.height, 0.0f)
            entity.addComponent(resizable)
        }.onFailure {
            Log.w(TAG, "ResizableComponent not attached to bottom PanelEntity: ${it.message}")
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBottomPanelView(context: Context): View {
        val rootFrame = XrBottomScreenContainer(context).apply {
            setBackgroundColor(Color.parseColor("#FF101218"))
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val mainColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val surfaceView = SurfaceView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            holder.setFixedSize(BOTTOM_WIDTH_PX, BOTTOM_SCREEN_HEIGHT_PX)
        }
        bottomSurfaceView = surfaceView

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                Log.d(TAG, "Bottom SurfaceView created")
            }

            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int
            ) {
                if (!isSpatialModeActive) return
                Log.i(TAG, "Bottom SurfaceView changed: ${width}x$height")
                val surface = holder.surface
                if (surface != null && surface.isValid) {
                    XrBridge.setSecondarySurface(surface)
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (isSpatialModeActive) {
                    XrBridge.setSecondarySurface(null)
                }
            }
        })

        var touchscreenPointerId = -1
        surfaceView.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                view.requestUnbufferedDispatch(event)
            }
            val pointerIndex = event.actionIndex
            val pointerId = event.getPointerId(pointerIndex)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    if (touchscreenPointerId == -1) {
                        touchscreenPointerId = pointerId
                        XrBridge.onSecondaryTouch(
                            true,
                            event.getX(pointerIndex),
                            event.getY(pointerIndex),
                            view.width,
                            view.height
                        )
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    val index = event.findPointerIndex(touchscreenPointerId)
                    if (index != -1) {
                        XrBridge.onSecondaryTouch(
                            true,
                            event.getX(index),
                            event.getY(index),
                            view.width,
                            view.height
                        )
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                    if (pointerId == touchscreenPointerId) {
                        XrBridge.onSecondaryTouch(false, 0f, 0f, view.width, view.height)
                        touchscreenPointerId = -1
                    }
                }
            }
            true
        }

        val controlBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(12, 8, 12, 8)
            setBackgroundColor(Color.parseColor("#FF181C26"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                BOTTOM_CONTROL_BAR_HEIGHT_PX
            )
            setOnHoverListener { _, _ ->
                wakeControlStrip()
                false
            }
        }
        primaryControlBar = controlBar

        val menuBtn = createControlButton(context, "Menu") {
            wakeControlStrip()
            XrBridge.toggleMenu()
        }

        val stereoBtn = createControlButton(
            context,
            if (settings.xrStereoEnabled) "3D: ON" else "3D: OFF"
        ) {
            wakeControlStrip()
            toggleStereo3d()
        }
        stereoToggleButton = stereoBtn

        val resBtn = createControlButton(
            context,
            formatResolutionLabel(XrBridge.getResolutionQuarters())
        ) {
            wakeControlStrip()
            cycleResolutionFactor()
        }
        resolutionButton = resBtn

        val depthMinusBtn = createControlButton(context, "-") {
            wakeControlStrip()
            adjustStereoDepth(-10)
        }

        val depthText = TextView(context).apply {
            text = "Depth ${settings.xrStereoDepth}%"
            setTextColor(Color.WHITE)
            textSize = 15f
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(10, 0, 10, 0)
        }
        depthLabel = depthText

        val depthPlusBtn = createControlButton(context, "+") {
            wakeControlStrip()
            adjustStereoDepth(10)
        }

        val toolsBtn = createControlButton(context, "Tools") {
            wakeControlStrip()
            toggleToolsTray()
        }

        val exitBtn = createControlButton(context, "2D Panel") {
            activity.window?.decorView?.post { exitSpatialMode() }
        }

        val fpsText = TextView(context).apply {
            text = "-- FPS"
            setTextColor(Color.parseColor("#FFB0BAC9"))
            textSize = 13.5f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(12, 8, 12, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF10131C"))
                cornerRadius = 20f
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(5, 0, 5, 0)
            }
        }
        fpsLabel = fpsText

        val hideBtn = createControlButton(context, "Hide") {
            setStripCollapsed(true)
        }

        controlBar.addView(menuBtn)
        controlBar.addView(stereoBtn)
        controlBar.addView(resBtn)
        controlBar.addView(depthMinusBtn)
        controlBar.addView(depthText)
        controlBar.addView(depthPlusBtn)
        controlBar.addView(toolsBtn)
        controlBar.addView(exitBtn)
        controlBar.addView(fpsText)
        controlBar.addView(hideBtn)

        mainColumn.addView(surfaceView)
        mainColumn.addView(controlBar)
        rootFrame.addView(mainColumn)

        val tray = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16, 12, 16, 12)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB181C26"))
                cornerRadius = 28f
            }
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = BOTTOM_CONTROL_BAR_HEIGHT_PX + 12
            }
        }
        toolsTray = tray

        val layoutBtn = createControlButton(
            context,
            formatLayoutPresetLabel(settings.xrLayoutPreset)
        ) {
            wakeControlStrip()
            toggleLayoutPreset()
        }
        layoutButton = layoutBtn

        val dimBtn = createControlButton(
            context,
            formatPassthroughLabel(settings.xrPassthroughMode)
        ) {
            wakeControlStrip()
            cyclePassthroughMode()
        }
        dimmerButton = dimBtn

        val recenterBtn = createControlButton(context, "Recenter") {
            wakeControlStrip()
            recenterPanels()
            setToolsTrayVisible(false)
        }

        tray.addView(layoutBtn)
        tray.addView(dimBtn)
        tray.addView(recenterBtn)
        rootFrame.addView(tray)

        val expandPill = createControlButton(context, "Controls") {
            setStripCollapsed(false)
        }.apply {
            alpha = 0.72f
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                setMargins(0, 0, 14, 14)
            }
        }
        collapsedPill = expandPill
        rootFrame.addView(expandPill)

        return rootFrame
    }

    private fun createControlButton(
        context: Context,
        label: String,
        onClick: () -> Unit
    ): Button = Button(context).apply {
        text = label
        isAllCaps = false
        isSingleLine = true
        setTextColor(Color.WHITE)
        textSize = 14.5f
        minimumWidth = 0
        minWidth = 0
        minimumHeight = 0
        minHeight = 0
        setPadding(15, 10, 15, 10)
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#FF2A3142"))
            cornerRadius = 22f
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(4, 0, 4, 0)
        }
        setOnClickListener { onClick() }
    }

    private fun update2dQuickBarVisibility() {
        val shouldShow = isAvailable() && !isSpatialModeActive && !activity.isFinishing && !activity.isDestroyed
        if (!shouldShow) {
            dismiss2dQuickBar()
            return
        }
        if (quickBar2d?.isShowing == true) return
        val anchor = activity.window?.decorView ?: return
        anchor.post {
            if (isSpatialModeActive || activity.isFinishing || activity.isDestroyed) return@post
            if (quickBar2d?.isShowing == true) return@post
            val bar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(12, 8, 12, 8)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#C8181C26"))
                    cornerRadius = 20f
                }
            }
            bar.addView(createControlButton(activity, "3D Spatial") {
                requestSpatialMode()
            })
            bar.addView(createControlButton(activity, "Menu") {
                XrBridge.toggleMenu()
            })
            val popup = PopupWindow(
                bar,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                false
            ).apply {
                isTouchable = true
                isOutsideTouchable = false
                isClippingEnabled = false
            }
            runCatching {
                popup.showAtLocation(anchor, Gravity.TOP or Gravity.END, 20, 20)
                quickBar2d = popup
            }
        }
    }

    private fun dismiss2dQuickBar() {
        runCatching { quickBar2d?.dismiss() }
        quickBar2d = null
    }

    private fun toggleToolsTray() {
        setToolsTrayVisible(!toolsTrayVisible)
    }

    private fun setToolsTrayVisible(visible: Boolean) {
        toolsTrayVisible = visible
        toolsTray?.visibility = if (visible && !stripCollapsed) View.VISIBLE else View.GONE
    }

    private fun setStripCollapsed(collapsed: Boolean) {
        stripCollapsed = collapsed
        primaryControlBar?.visibility = if (collapsed) View.GONE else View.VISIBLE
        toolsTray?.visibility = if (!collapsed && toolsTrayVisible) View.VISIBLE else View.GONE
        collapsedPill?.visibility = if (collapsed) View.VISIBLE else View.GONE
        if (!collapsed) {
            wakeControlStrip()
        } else {
            cancelIdleDimTimer()
        }
    }

    private fun wakeControlStrip() {
        primaryControlBar?.animate()?.alpha(1.0f)?.setDuration(150L)?.start()
        resetIdleDimTimer()
    }

    private fun resetIdleDimTimer() {
        cancelIdleDimTimer()
        if (!isSpatialModeActive || stripCollapsed) return
        val r = Runnable {
            if (isSpatialModeActive && !stripCollapsed && !toolsTrayVisible) {
                primaryControlBar?.animate()?.alpha(IDLE_STRIP_ALPHA)?.setDuration(400L)?.start()
            }
        }
        idleDimRunnable = r
        uiHandler.postDelayed(r, IDLE_DIM_DELAY_MS)
    }

    private fun cancelIdleDimTimer() {
        idleDimRunnable?.let { uiHandler.removeCallbacks(it) }
        idleDimRunnable = null
    }

    private fun formatLayoutPresetLabel(preset: Int): String =
        if (preset == LAYOUT_CINEMA) "Cinema" else "Stacked"

    private fun toggleLayoutPreset() {
        val next = if (settings.xrLayoutPreset == LAYOUT_CINEMA) LAYOUT_STACKED else LAYOUT_CINEMA
        settings.xrLayoutPreset = next
        settings.clearXrCustomLayouts()
        layoutButton?.text = formatLayoutPresetLabel(next)
        applyLayoutPreset(next)
    }

    private fun applyLayoutPreset(preset: Int) {
        val topPose = if (preset == LAYOUT_CINEMA) TOP_CINEMA_POSE else TOP_DEFAULT_POSE
        val topSize = if (preset == LAYOUT_CINEMA) TOP_CINEMA_SIZE_M else TOP_DEFAULT_SIZE_M
        val bottomPose = if (preset == LAYOUT_CINEMA) BOTTOM_CINEMA_POSE else BOTTOM_DEFAULT_POSE
        val bottomSize = if (preset == LAYOUT_CINEMA) BOTTOM_CINEMA_SIZE_M else BOTTOM_DEFAULT_SIZE_M

        currentTopWidthM = topSize.width
        currentBottomWidthM = bottomSize.width

        topSurfaceEntity?.apply {
            setPose(topPose)
            shape = SurfaceEntity.Shape.Quad(topSize)
            updateTopSurfaceResolution(this)
        }
        bottomPanelEntity?.apply {
            setPose(bottomPose)
            size = bottomSize
        }
    }

    private fun formatPassthroughLabel(mode: Int): String = when (mode) {
        PASSTHROUGH_DIM -> "Room: Dim"
        PASSTHROUGH_DARK -> "Room: Dark"
        else -> "Room: Full"
    }

    private fun cyclePassthroughMode() {
        val next = (settings.xrPassthroughMode + 1) % 3
        settings.xrPassthroughMode = next
        dimmerButton?.text = formatPassthroughLabel(next)
        applyPassthroughMode(next)
    }

    private fun applyPassthroughMode(mode: Int) {
        val opacity = when (mode) {
            PASSTHROUGH_DIM -> 0.35f
            PASSTHROUGH_DARK -> 0.0f
            else -> SpatialEnvironment.NO_PASSTHROUGH_OPACITY_PREFERENCE
        }
        runCatching {
            session?.scene?.spatialEnvironment?.preferredPassthroughOpacity = opacity
        }.onFailure {
            Log.w(TAG, "Failed to set passthrough opacity=$opacity: ${it.message}")
        }
    }

    private fun resolveInitialTopLayout(): Pair<Pose, Float> {
        if (settings.xrHasCustomTopLayout) {
            settings.loadXrPose(PREF_TOP_POSE)?.let { arr ->
                val pose = Pose(
                    Vector3(arr[0], arr[1], arr[2]),
                    Quaternion(arr[3], arr[4], arr[5], arr[6])
                )
                val width = arr[7].coerceIn(0.40f, 2.40f)
                return pose to width
            }
        }
        return if (settings.xrLayoutPreset == LAYOUT_CINEMA) {
            TOP_CINEMA_POSE to TOP_CINEMA_SIZE_M.width
        } else {
            TOP_DEFAULT_POSE to TOP_DEFAULT_SIZE_M.width
        }
    }

    private fun resolveInitialBottomLayout(): Pair<Pose, Float> {
        if (settings.xrHasCustomBottomLayout) {
            settings.loadXrPose(PREF_BOTTOM_POSE)?.let { arr ->
                val pose = Pose(
                    Vector3(arr[0], arr[1], arr[2]),
                    Quaternion(arr[3], arr[4], arr[5], arr[6])
                )
                val width = arr[7].coerceIn(0.26f, 1.60f)
                return pose to width
            }
        }
        return if (settings.xrLayoutPreset == LAYOUT_CINEMA) {
            BOTTOM_CINEMA_POSE to BOTTOM_CINEMA_SIZE_M.width
        } else {
            BOTTOM_DEFAULT_POSE to BOTTOM_DEFAULT_SIZE_M.width
        }
    }

    private fun persistTopLayout(pose: Pose, width: Float) {
        settings.saveXrPose(
            PREF_TOP_POSE,
            pose.translation.x,
            pose.translation.y,
            pose.translation.z,
            pose.rotation.x,
            pose.rotation.y,
            pose.rotation.z,
            pose.rotation.w,
            width
        )
        settings.xrHasCustomTopLayout = true
    }

    private fun persistBottomLayout(pose: Pose, width: Float) {
        settings.saveXrPose(
            PREF_BOTTOM_POSE,
            pose.translation.x,
            pose.translation.y,
            pose.translation.z,
            pose.rotation.x,
            pose.rotation.y,
            pose.rotation.z,
            pose.rotation.w,
            width
        )
        settings.xrHasCustomBottomLayout = true
    }

    private fun currentGameKey(): String? {
        val titleId = XrBridge.getRunningTitleId()
        return if (titleId != 0L) String.format("%016X", titleId) else null
    }

    private fun applyPerGameXrProfile() {
        if (perGameProfileApplied) return
        val gameKey = currentGameKey() ?: return
        perGameProfileApplied = true

        settings.getGameXrDepth(gameKey)?.let { savedDepth ->
            settings.xrStereoDepth = savedDepth
            XrBridge.setStereoDepth(savedDepth)
            depthLabel?.text = "Depth $savedDepth%"
        }
        settings.getGameXrResolutionQuarters(gameKey)?.let { savedQ ->
            XrBridge.setResolutionQuarters(savedQ)
            resolutionButton?.text = formatResolutionLabel(savedQ)
            topSurfaceEntity?.let { updateTopSurfaceResolution(it) }
        }
    }

    private fun startFpsMonitor() {
        stopFpsMonitor()
        val runnable = object : Runnable {
            override fun run() {
                if (!isSpatialModeActive || activity.isFinishing || activity.isDestroyed) {
                    return
                }
                val label = fpsLabel
                if (label != null && XrBridge.isRunning()) {
                    val stats = XrBridge.getPerfStats()
                    val fps = if (stats.size > 0) stats[0] else 0
                    val speed = if (stats.size > 1) stats[1] else 0
                    if (fps > 0) {
                        label.text = "$fps FPS ($speed%)"
                        collapsedPill?.text = "Controls • ${fps}fps"
                        val color = when {
                            speed >= 95 -> "#FF8BE9A0"
                            speed >= 75 -> "#FFFFD166"
                            else -> "#FFFF7B7B"
                        }
                        label.setTextColor(Color.parseColor(color))
                    } else {
                        label.text = "-- FPS"
                        label.setTextColor(Color.parseColor("#FFB0BAC9"))
                    }
                    resolutionButton?.text = formatResolutionLabel(XrBridge.getResolutionQuarters())
                }
                uiHandler.postDelayed(this, FPS_UPDATE_INTERVAL_MS)
            }
        }
        fpsUpdater = runnable
        uiHandler.post(runnable)
    }

    private fun stopFpsMonitor() {
        fpsUpdater?.let { uiHandler.removeCallbacks(it) }
        fpsUpdater = null
    }

    @OptIn(ExperimentalSurfaceEntityPixelDimensionsApi::class)
    private fun toggleStereo3d() {
        val topEntity = topSurfaceEntity ?: return
        val newEnabled = !settings.xrStereoEnabled
        settings.xrStereoEnabled = newEnabled

        topEntity.stereoMode = if (newEnabled) {
            SurfaceEntity.StereoMode.SIDE_BY_SIDE
        } else {
            SurfaceEntity.StereoMode.MONO
        }
        topEntity.setSurfacePixelDimensions(
            computeTopPixelDimensions(newEnabled, currentTopWidthM)
        )

        if (newEnabled && settings.xrStereoDepth == 0) {
            settings.xrStereoDepth = DEFAULT_XR_STEREO_DEPTH
            XrBridge.setStereoDepth(DEFAULT_XR_STEREO_DEPTH)
            depthLabel?.text = "Depth ${DEFAULT_XR_STEREO_DEPTH}%"
        }
        XrBridge.setStereoEnabled(newEnabled)
        XrBridge.setPrimarySurface(topEntity.getSurface())

        stereoToggleButton?.text = if (newEnabled) "3D: ON" else "3D: OFF"
    }

    private fun formatResolutionLabel(quarters: Int): String {
        val clamped = quarters.coerceIn(4, 16)
        return if (clamped % 4 == 0) {
            "${clamped / 4}x"
        } else {
            String.format("%.2gx", clamped / 4.0f)
        }
    }

    private fun computeTopPixelDimensions(stereoEnabled: Boolean, widthMeters: Float): IntSize2d {
        val configuredQuarters = XrBridge.getResolutionQuarters().coerceIn(4, 16)
        val baseScale = ((configuredQuarters + 3) / 4).coerceIn(1, 4)
        val resizeBonus = if (widthMeters >= LARGE_PANEL_WIDTH_THRESHOLD_M) 1 else 0
        val scale = (baseScale + resizeBonus).coerceIn(MIN_TOP_SURFACE_SCALE, MAX_TOP_SURFACE_SCALE)
        val perEyeWidth = NATIVE_TOP_WIDTH_PX * scale
        val height = NATIVE_TOP_HEIGHT_PX * scale
        val width = if (stereoEnabled) perEyeWidth * 2 else perEyeWidth
        return IntSize2d(width, height)
    }

    @OptIn(ExperimentalSurfaceEntityPixelDimensionsApi::class)
    private fun updateTopSurfaceResolution(entity: SurfaceEntity) {
        val newPixels = computeTopPixelDimensions(settings.xrStereoEnabled, currentTopWidthM)
        entity.setSurfacePixelDimensions(newPixels)
        XrBridge.setPrimarySurface(entity.getSurface())
        Log.i(
            TAG,
            "Updated top SurfaceEntity pixels to ${newPixels.width}x${newPixels.height} (width=${currentTopWidthM}m)"
        )
    }

    private fun cycleResolutionFactor() {
        val currentFactor = (XrBridge.getResolutionQuarters() + 2) / 4
        val nextFactor = when (currentFactor) {
            1 -> 2
            2 -> 3
            3 -> 4
            else -> 1
        }
        val nextQuarters = nextFactor * 4
        currentGameKey()?.let { settings.setGameXrResolutionQuarters(it, nextQuarters) }
        XrBridge.setResolutionQuarters(nextQuarters)
        resolutionButton?.text = formatResolutionLabel(nextQuarters)
        topSurfaceEntity?.let { updateTopSurfaceResolution(it) }
    }

    private fun applyInitialXrQualityDefaults() {
        if (settings.xrQualityDefaultsApplied) return
        settings.xrQualityDefaultsApplied = true
        if (XrBridge.getResolutionQuarters() < DEFAULT_XR_RESOLUTION_QUARTERS) {
            XrBridge.setResolutionQuarters(DEFAULT_XR_RESOLUTION_QUARTERS)
        }
        Log.i(TAG, "Applied XR high-res defaults: ${DEFAULT_XR_RESOLUTION_QUARTERS / 4}x")
    }

    private fun adjustStereoDepth(delta: Int) {
        val updated = (settings.xrStereoDepth + delta).coerceIn(0, 100)
        settings.xrStereoDepth = updated
        currentGameKey()?.let { settings.setGameXrDepth(it, updated) }
        XrBridge.setStereoDepth(updated)
        depthLabel?.text = "Depth $updated%"
    }

    private fun recenterPanels() {
        settings.clearXrCustomLayouts()
        xrRootEntity?.apply {
            setPose(Pose.Identity)
            setScale(1.0f)
        }
        applyLayoutPreset(settings.xrLayoutPreset)
    }

    private fun updateMainPanelVisibility() {
        val mainPanel = session?.scene?.mainPanelEntity ?: return
        // Hide MainPanelEntity once emulation starts so only the stereo 3D top screen
        // and interactive bottom touchscreen float cleanly in Full Space.
        val shouldShowMainPanel = !emulationStarted
        runCatching {
            mainPanel.setEnabled(shouldShowMainPanel)
            if (shouldShowMainPanel) {
                mainPanel.setScale(1.0f)
            }
        }
    }

    /**
     * Forwards gamepad key and joystick events from the Bottom Screen spatial PanelEntity
     * directly into Pocket Native's native input Pad so controllers keep working regardless
     * of which XR panel has focus.
     */
    private class XrBottomScreenContainer(context: Context) : FrameLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (XrBridge.onKeyEvent(event.keyCode, event.action)) {
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            val isJoystick = (event.source and InputDevice.SOURCE_CLASS_JOYSTICK) == InputDevice.SOURCE_CLASS_JOYSTICK
            if (isJoystick && event.action == MotionEvent.ACTION_MOVE) {
                val x = event.getAxisValue(MotionEvent.AXIS_X)
                val y = event.getAxisValue(MotionEvent.AXIS_Y)
                val z = event.getAxisValue(MotionEvent.AXIS_Z)
                val rz = event.getAxisValue(MotionEvent.AXIS_RZ)
                val rx = if (z == 0f && rz == 0f) event.getAxisValue(MotionEvent.AXIS_RX) else z
                val ry = if (z == 0f && rz == 0f) event.getAxisValue(MotionEvent.AXIS_RY) else rz
                val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
                val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
                val lTrigger = maxOf(
                    event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                    event.getAxisValue(MotionEvent.AXIS_BRAKE)
                )
                val rTrigger = maxOf(
                    event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                    event.getAxisValue(MotionEvent.AXIS_GAS)
                )
                XrBridge.onJoystickEvent(x, y, rx, ry, hatX, hatY, lTrigger, rTrigger)
                return true
            }
            return super.dispatchGenericMotionEvent(event)
        }
    }

    companion object {
        private const val TAG = "PocketNativeXr"

        private const val NATIVE_TOP_WIDTH_PX = 400
        private const val NATIVE_TOP_HEIGHT_PX = 240
        private const val MIN_TOP_SURFACE_SCALE = 3
        private const val MAX_TOP_SURFACE_SCALE = 5
        private const val DEFAULT_XR_RESOLUTION_QUARTERS = 12 // 3x
        private const val LARGE_PANEL_WIDTH_THRESHOLD_M = 1.10f
        private const val TOP_ASPECT_RATIO = 400f / 240f

        private const val BOTTOM_WIDTH_PX = 1280
        private const val BOTTOM_SCREEN_HEIGHT_PX = 960
        private const val BOTTOM_CONTROL_BAR_HEIGHT_PX = 144
        private const val BOTTOM_TOTAL_HEIGHT_PX =
            BOTTOM_SCREEN_HEIGHT_PX + BOTTOM_CONTROL_BAR_HEIGHT_PX
        private const val BOTTOM_PANEL_ASPECT_RATIO =
            BOTTOM_WIDTH_PX.toFloat() / BOTTOM_TOTAL_HEIGHT_PX.toFloat()

        private const val DEFAULT_XR_STEREO_DEPTH = 50
        private const val FPS_UPDATE_INTERVAL_MS = 1000L
        private const val IDLE_DIM_DELAY_MS = 6000L
        private const val IDLE_STRIP_ALPHA = 0.68f
        private const val EDGE_FEATHER_LR = 0.01f
        private const val EDGE_FEATHER_TB = 0.01f

        private const val LAYOUT_STACKED = 0
        private const val LAYOUT_CINEMA = 1

        private const val PASSTHROUGH_FULL = 0
        private const val PASSTHROUGH_DIM = 1
        private const val PASSTHROUGH_DARK = 2

        private const val PREF_TOP_POSE = "XrTopPose"
        private const val PREF_BOTTOM_POSE = "XrBottomPose"

        // Stacked preset: both 3DS screens + control bar fit comfortably inside XR glasses vertical FOV.
        private val TOP_DEFAULT_SIZE_M = FloatSize2d(0.68f, 0.68f / TOP_ASPECT_RATIO)
        private val BOTTOM_DEFAULT_SIZE_M = FloatSize2d(0.36f, 0.36f / BOTTOM_PANEL_ASPECT_RATIO)
        private val TOP_DEFAULT_POSE = Pose(Vector3(0.0f, 0.17f, 0.0f))
        private val BOTTOM_DEFAULT_POSE = Pose(
            Vector3(0.0f, -0.21f, 0.06f),
            Quaternion.fromEulerAngles(-12.0f, 0.0f, 0.0f)
        )

        // Cinema preset: giant eye-level 3D screen (triggers 5x pixel buffer) + compact bottom-right touchscreen.
        private val TOP_CINEMA_SIZE_M = FloatSize2d(1.18f, 1.18f / TOP_ASPECT_RATIO)
        private val BOTTOM_CINEMA_SIZE_M = FloatSize2d(0.30f, 0.30f / BOTTOM_PANEL_ASPECT_RATIO)
        private val TOP_CINEMA_POSE = Pose(Vector3(0.0f, 0.12f, -0.10f))
        private val BOTTOM_CINEMA_POSE = Pose(
            Vector3(0.56f, -0.26f, 0.10f),
            Quaternion.fromEulerAngles(-10.0f, -18.0f, 0.0f)
        )
    }
}
