package com.jazzy.tidepool;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.util.Collections;

/**
 * Quest 3 passthrough camera "50" (left) via Camera2 into a SurfaceTexture (OES texture).
 * Needs android.permission.CAMERA + horizonos.permission.HEADSET_CAMERA.
 */
public class CamFeed {
    static final String ID = "50";
    final SurfaceTexture st;
    volatile boolean frameReady = false, running = false;
    int width = 1280, height = 1280;
    // normalized intrinsics of the stream (fx, fy, cx, cy), lens quaternion (x y z w), translation
    final float[] intr = {1171.98571777f / 1280, 1171.98571777f / 1280,
            (872.78216553f - 224) / 1280, (866.11419678f - 224) / 1280};
    final float[] lensQ = {-0.99528128f, -0.00408692f, -0.00338849f, 0.09688675f};
    final float[] lensT = {-0.03189706f, -0.01583370f, -0.06307930f};
    String info = "camera: not started";
    HandlerThread thread;
    CameraDevice dev;

    CamFeed(int oesTex) {
        st = new SurfaceTexture(oesTex);
        st.setOnFrameAvailableListener(t -> frameReady = true);
    }

    // resident app: another app (a VR game, the system) can take camera "50"; keep trying while wanted
    volatile boolean wanted = false;
    boolean opening = false;
    Context appCtx;
    final Handler main = new Handler(android.os.Looper.getMainLooper());
    final Runnable retry = () -> { if (wanted && !running && !opening) start(appCtx); };

    void start(Context ctx) {
        wanted = true;
        appCtx = ctx.getApplicationContext();
        if (running || opening) return;
        opening = true;
        if (thread != null) thread.quitSafely();
        thread = new HandlerThread("cam");
        thread.start();
        Handler h = new Handler(thread.getLooper());
        try {
            CameraManager cm = ctx.getSystemService(CameraManager.class);
            CameraCharacteristics cc = cm.getCameraCharacteristics(ID);
            StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size best = null;
            for (Size s : map.getOutputSizes(SurfaceTexture.class)) {
                if (best == null || Math.abs(s.getWidth() - 1280) + Math.abs(s.getHeight() - 1280)
                        < Math.abs(best.getWidth() - 1280) + Math.abs(best.getHeight() - 1280)) best = s;
            }
            width = best.getWidth(); height = best.getHeight();
            float[] k = cc.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION);
            Rect act = cc.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            float[] q = cc.get(CameraCharacteristics.LENS_POSE_ROTATION);
            float[] t = cc.get(CameraCharacteristics.LENS_POSE_TRANSLATION);
            if (k != null && act != null) {   // stream = unscaled centre crop of the sensor
                float ox = (act.width() - width) / 2f, oy = (act.height() - height) / 2f;
                intr[0] = k[0] / width; intr[1] = k[1] / height;
                intr[2] = (k[2] - ox) / width; intr[3] = (k[3] - oy) / height;
            }
            if (q != null) System.arraycopy(q, 0, lensQ, 0, 4);
            if (t != null) System.arraycopy(t, 0, lensT, 0, 3);
            st.setDefaultBufferSize(width, height);
            info = String.format("camera %s %dx%d intr %.3f %.3f %.3f %.3f", ID, width, height,
                    intr[0], intr[1], intr[2], intr[3]);
            Log.i(LauncherActivity.TAG, "CAM " + info);
            final Surface surf = new Surface(st);
            cm.openCamera(ID, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    dev = d;
                    if (!wanted) { d.close(); dev = null; opening = false; return; }
                    try {
                        d.createCaptureSession(Collections.singletonList(surf), new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession s) {
                                try {
                                    CaptureRequest.Builder rb = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                    rb.addTarget(surf);
                                    s.setRepeatingRequest(rb.build(), null, h);
                                    running = true; opening = false;
                                    Log.i(LauncherActivity.TAG, "CAM streaming");
                                } catch (Exception e) { fail(e); }
                            }
                            @Override public void onConfigureFailed(CameraCaptureSession s) { fail(new Exception("configure failed")); }
                        }, h);
                    } catch (Exception e) { fail(e); }
                }
                @Override public void onDisconnected(CameraDevice d) {
                    d.close(); running = false; opening = false;
                    if (dev == d) dev = null;
                    Log.i(LauncherActivity.TAG, "CAM disconnected (another app took it?)");
                    if (wanted) main.postDelayed(retry, 3000);
                }
                @Override public void onError(CameraDevice d, int err) { fail(new Exception("error " + err)); d.close(); }
            }, h);
        } catch (Throwable e) {
            fail(e);
        }
    }

    void fail(Throwable e) {
        info = "camera failed: " + e;
        running = false; opening = false;
        if (wanted) main.postDelayed(retry, 3000);
        Log.e(LauncherActivity.TAG, "CAM " + info);
    }

    void stop() {
        wanted = false;
        main.removeCallbacks(retry);
        running = false; opening = false;
        if (dev != null) { dev.close(); dev = null; }
        if (thread != null) { thread.quitSafely(); thread = null; }
    }
}
