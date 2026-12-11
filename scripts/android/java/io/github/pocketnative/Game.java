package io.github.pocketnative;

import android.app.NativeActivity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleRegistry;
import io.github.pocketnative.xr.XrBridge;
import io.github.pocketnative.xr.XrDeviceUtil;
import io.github.pocketnative.xr.XrSpatialEmulationManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A game, in a process of its own: the NativeActivity libpocketnative.so runs,
 * full screen and in the orientation the launcher asks for. The game's folder
 * comes in the "game" extra, which android_main reads.
 */
public final class Game extends NativeActivity implements LifecycleOwner {
    private final LifecycleRegistry lifecycleRegistry = new LifecycleRegistry(this);
    private XrSpatialEmulationManager xrSpatialManager;

    @Override
    public Lifecycle getLifecycle() {
        return lifecycleRegistry;
    }

    @Override
    protected void onCreate(Bundle state) {
        boolean isXr = XrDeviceUtil.isAndroidXr(this);
        XrBridge.setXrDevice(isXr);
        // Skip orientation locking on Android XR so spatial panels remain freely resizable.
        if (!isXr) {
            String orientation = getIntent().getStringExtra("orientation");
            if ("portrait".equals(orientation)) {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
            } else if ("landscape".equals(orientation)) {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            } else {
                // turning with the phone, the screens laid out again each time
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR);
            }
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // which game this process plays, for the launcher to bring it back
        // rather than start another over it
        try (FileOutputStream out = new FileOutputStream(new File(getFilesDir(), "playing"))) {
            out.write(String.valueOf(getIntent().getStringExtra("game")).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
        super.onCreate(state);
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE);
        if (!isXr) {
            hideBars();
        }
        if (XrDeviceUtil.hasSpatialApi(this)) {
            xrSpatialManager = new XrSpatialEmulationManager(this);
            xrSpatialManager.initialize();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START);
    }

    @Override
    protected void onResume() {
        super.onResume();
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME);
    }

    @Override
    protected void onPause() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE);
        super.onPause();
    }

    @Override
    protected void onStop() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (xrSpatialManager != null) {
            xrSpatialManager.onDestroy();
            xrSpatialManager = null;
        }
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY);
        super.onDestroy();
    }

    /** Called from native once shader preparation completes and the game loop starts. */
    public void onEmulationStarted() {
        runOnUiThread(() -> {
            if (xrSpatialManager != null) {
                xrSpatialManager.onEmulationStarted();
            }
        });
    }

    /** Called from native whenever Pocket Native's in-game menu opens or closes. */
    public void onMenuVisibilityChanged(final boolean visible) {
        runOnUiThread(() -> {
            if (xrSpatialManager != null) {
                xrSpatialManager.onMenuVisibilityChanged(visible);
            }
        });
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && !XrDeviceUtil.isAndroidXr(this)) {
            hideBars();
        }
    }

    private void hideBars() {
        WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) {
            bars.hide(WindowInsets.Type.systemBars());
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    /**
     * ends the game, from the game's thread, its exit code 3 asking for it
     * again: waits until the activity is finishing, so that the process may
     * end right after.
     */
    public void finishWith(final int code) {
        final CountDownLatch done = new CountDownLatch(1);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (xrSpatialManager != null) {
                    xrSpatialManager.onDestroy();
                    xrSpatialManager = null;
                }
                // Reset: the launcher starts the game again once this
                // process has ended
                if (code == 3) {
                    startActivity(new Intent("io.github.pocketnative.PLAY").setClass(Game.this, Launcher.class)
                            .putExtra("game", getIntent().getStringExtra("game")).putExtra("again", true));
                }
                finish();
                done.countDown();
            }
        });
        try {
            done.await(1, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
    }
}
