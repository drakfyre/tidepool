package com.example.stereowindow;

import android.app.Activity;
import android.util.Log;

/** Head pose from a headless OpenXR session (native/headtrack.c). */
public class HeadTracker {
    static boolean loaded;
    static {
        try {
            System.loadLibrary("openxr_loader");
            System.loadLibrary("headtrack");
            loaded = true;
        } catch (Throwable t) {
            Log.e("Tidepool", "HEAD load failed", t);
        }
    }

    static native int nativeStart(Activity a);
    static native void nativeStop();
    static native int nativeGetPose(float[] out28);
    static native String nativeStatus();
    static native String nativeExtensions();
    static native int nativePoseAt(long monotonicNs, float[] out7);

    /** Runtime's head pose (qx qy qz qw px py pz, stationary space) at a System.nanoTime() moment. */
    public static boolean poseAt(long ns, float[] out7) {
        return loaded && (nativePoseAt(ns, out7) & 3) == 3;
    }

    static Activity owner;

    public static int start(Activity a) {
        if (!loaded) return -100;
        owner = a;
        int r = nativeStart(a);
        Log.i("Tidepool", "HEAD start=" + r + " " + nativeStatus());
        Log.i("Tidepool", "XREXT " + nativeExtensions());
        return r;
    }

    /** Only the activity that owns the tracker may stop it (an old, recreated one must not). */
    public static void stop(Activity a) { if (loaded && a == owner) { nativeStop(); owner = null; } }

    /** Fills local[7] (qx qy qz qw px py pz) and stage[7]; returns flags (1/2 local, 4/8 stage). */
    public static int get(float[] out28) { return loaded ? nativeGetPose(out28) : 0; }

    public static String status() { return loaded ? nativeStatus() : "native lib not loaded"; }
}
