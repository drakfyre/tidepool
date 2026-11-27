package com.jazzy.tidepool;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * EXPERIMENT (branch overlay-probe, 2026-11-27): can a calorie read-out stay visible over immersive games?
 *  variant 1: a plain TYPE_APPLICATION_OVERLAY window (needs "display over other apps")
 *  variant 2: Horizon's VolumetricWindowManager.addWindow(VolumetricWindowPlacementParams) with our own
 *             view (SurfaceControlViewHost package), a chosen volumetric window type and hints.
 * Driven from the TRACKER_TEST broadcast (runs in ":tracker"):
 *   --ei overlay 0|1|2  [--ei vtype N] [--el hints N] [--ef ow METRES]   (0 = remove)
 *   --ez overlay_types true   logs VOLUMETRIC_WINDOW_TYPE_* / HINT_* values
 * Results go to logcat (tag Tidepool, "OVERLAY ...").
 */
final class OverlayProbe {
    static final String TAG = "Tidepool";
    final Context ctx;
    final Handler main = new Handler(Looper.getMainLooper());
    TextView plain;                       // variant 1
    Object host;                          // variant 2: SurfaceControlViewHost
    Object token;                         // variant 2: the VolumetricWindowToken we got back
    Object vwm;

    OverlayProbe(Context c) { ctx = c; }

    TextView label() {
        TextView t = new TextView(ctx);
        t.setText("🔥 Tidepool overlay test");
        t.setTextColor(Color.WHITE);
        t.setTextSize(22);
        t.setPadding(28, 14, 28, 16);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xcc301040); g.setCornerRadius(40); g.setStroke(3, 0xffff7fbf);
        t.setBackground(g);
        return t;
    }

    void logTypes() {
        try {
            for (String cn : new String[]{"horizonos.app.volumetricwindow.VolumetricWindowManager", "horizonos.app.volumetricwindow.VolumetricWindowPlacementParams"}) {
                Class<?> c = Class.forName(cn);
                for (Field f : c.getFields())
                    if (f.getName().startsWith("VOLUMETRIC_WINDOW_TYPE_") || f.getName().startsWith("HINT_") || f.getName().startsWith("VOLUMETRIC_WINDOW_FLAG_"))
                        Log.i(TAG, "OVERLAY const " + c.getSimpleName() + "." + f.getName() + " = " + f.get(null));
            }
        } catch (Throwable t) { Log.w(TAG, "OVERLAY types", t); }
    }

    void set(int variant, int vtype, long hints, float widthM) {
        main.post(() -> {
            remove();
            try {
                if (variant == 1) plainOverlay();
                else if (variant == 2) volumetric(vtype, hints, widthM);
            } catch (Throwable t) { Log.w(TAG, "OVERLAY variant " + variant + " failed", t); }
        });
    }

    void plainOverlay() {
        boolean can = android.provider.Settings.canDrawOverlays(ctx);
        WindowManager wm = ctx.getSystemService(WindowManager.class);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.setTitle("TidepoolOverlay");
        plain = label();
        wm.addView(plain, lp);
        Log.i(TAG, "OVERLAY variant 1 added (canDrawOverlays=" + can + ")");
    }

    void volumetric(int vtype, long hints, float widthM) throws Exception {
        HiddenApi.exempt("Lhorizonos/");
        Class<?> vwmC = Class.forName("horizonos.app.volumetricwindow.VolumetricWindowManager");
        vwm = ctx.getSystemService(vwmC);
        // our view, rendered by this process into a surface Horizon composites
        Display d = ctx.getSystemService(android.hardware.display.DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        Class<?> hostC = Class.forName("android.view.SurfaceControlViewHost");
        host = hostC.getConstructor(Context.class, Display.class, android.os.IBinder.class).newInstance(ctx, d, new android.os.Binder());
        TextView v = label();
        int w = 900, h = 160;
        hostC.getMethod("setView", android.view.View.class, int.class, int.class).invoke(host, v, w, h);
        Object pkg = hostC.getMethod("getSurfacePackage").invoke(host);
        Class<?> bC = Class.forName("horizonos.app.volumetricwindow.VolumetricWindowPlacementParams$Builder");
        Object b = bC.getConstructor().newInstance();
        bC.getMethod("setName", String.class).invoke(b, "TidepoolOverlay");
        bC.getMethod("setVolumetricWindowType", int.class).invoke(b, vtype);
        bC.getMethod("setHints", long.class).invoke(b, hints);
        bC.getMethod("setVisible", boolean.class).invoke(b, true);
        bC.getMethod("setRequestedSurfaceSize", android.util.Size.class).invoke(b, new android.util.Size(w, h));
        try {
            Class<?> ext = Class.forName("horizonos.graphics.Extent3f");
            Object e = ext.getConstructor(float.class, float.class, float.class).newInstance(widthM, widthM * h / w, 0f);
            bC.getMethod("setRequestedBounds", ext).invoke(b, e);
        } catch (Throwable t) { Log.i(TAG, "OVERLAY no bounds: " + t); }
        bC.getMethod("setSurfacePackage", Class.forName("android.view.SurfaceControlViewHost$SurfacePackage")).invoke(b, pkg);
        Object params = bC.getMethod("build").invoke(b);
        Class<?> cbC = Class.forName("horizonos.app.volumetricwindow.VolumetricWindowManager$VolumetricWindowPlacementCallback");
        Object cb = Proxy.newProxyInstance(cbC.getClassLoader(), new Class<?>[]{cbC}, (proxy, m, args) -> {
            if (m.getName().equals("onSuccess")) { token = args[0]; Log.i(TAG, "OVERLAY variant 2 type " + vtype + " hints " + hints + " -> SUCCESS " + args[0]); }
            else if (m.getName().equals("onFailure")) Log.i(TAG, "OVERLAY variant 2 type " + vtype + " hints " + hints + " -> FAILURE " + args[0] + " " + args[1]);
            return null;
        });
        Method add = vwmC.getMethod("addWindow", params.getClass(), java.util.concurrent.Executor.class, cbC);
        add.invoke(vwm, params, (java.util.concurrent.Executor) main::post, cb);
        Log.i(TAG, "OVERLAY variant 2 requested: type " + vtype + " hints " + hints + " width " + widthM + " m");
    }

    void remove() {
        try { if (plain != null) ctx.getSystemService(WindowManager.class).removeView(plain); } catch (Throwable ignored) { }
        plain = null;
        try {
            if (token != null && vwm != null)
                for (Method m : vwm.getClass().getMethods())
                    if (m.getName().equals("removeWindow") && m.getParameterCount() == 1) { m.invoke(vwm, token); Log.i(TAG, "OVERLAY removed " + token); break; }
        } catch (Throwable t) { Log.i(TAG, "OVERLAY remove: " + t); }
        token = null;
        try { if (host != null) host.getClass().getMethod("release").invoke(host); } catch (Throwable ignored) { }
        host = null;
    }

    /** Is a game (immersive app) in front right now? */
    String immersiveApp() {
        try {
            if (vwm == null) vwm = ctx.getSystemService(Class.forName("horizonos.app.volumetricwindow.VolumetricWindowManager"));
            return String.valueOf(vwm.getClass().getMethod("getActiveImmersiveAppPackage").invoke(vwm));
        } catch (Throwable t) { return "? " + t; }
    }
}
