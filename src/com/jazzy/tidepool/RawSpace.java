package com.jazzy.tidepool;

import android.util.Log;

import com.example.stereowindow.HeadTracker;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Horizon reports window poses in its own RAW space (horizonos SpaceManagerClient), while our head
 * pose comes from OpenXR's STATIONARY space. They usually coincide but not always: after a reboot
 * (2026-11-27) RAW was ~1 m away from stationary and the stereo was locked to the wrong head spot.
 *
 * Fix: SpaceManager also knows the HEAD in RAW (reference type 1). Sampling the head in both spaces
 * at the same past moment gives the rigid transform stationary -> RAW. Window poses are then mapped
 * RAW -> stationary before anything else uses them. Needs HiddenApi (SpaceManagerClient is hidden).
 */
final class RawSpace {
    static final String TAG = LauncherActivity.TAG;

    Method getPose, mPos, mOri;
    final Method[] mXyzw = new Method[4], mPxyz = new Method[3];
    Object raw, head;
    boolean ok;
    String why = "not started";

    /** Current transform stationary -> RAW: q (x y z w), p. valid once a good sample came in. */
    final float[] tq = {0, 0, 0, 1}, tp = new float[3];
    volatile boolean valid;
    int samples, jumps;
    float lastErrPos, lastErrDeg;

    boolean init() {
        if (ok) return true;
        if (!HiddenApi.exempt("Lhorizonos/app/volumetricwindow/spaces/")) { why = "hidden-api bypass failed"; return false; }
        try {
            Class<?> c = Class.forName("horizonos.app.volumetricwindow.spaces.SpaceManagerClient");
            Class<?> sp = Class.forName("horizonos.app.volumetricwindow.spaces.SpaceManagerClient$Space");
            Class<?> rs = Class.forName("horizonos.app.volumetricwindow.spaces.SpaceManagerClient$ReferenceSpace");
            raw = c.getMethod("createRawReferenceSpace").invoke(null);
            Field h = c.getDeclaredField("sNativeHandle"); h.setAccessible(true);
            Method cr = c.getDeclaredMethod("nativeSpaceCreateReference", long.class, int.class); cr.setAccessible(true);
            long hp = (Long) cr.invoke(null, h.getLong(null), 1);          // 1 = the head (verified: matches the XR head)
            if (hp == 0) { why = "no head space"; return false; }
            Constructor<?> k = rs.getDeclaredConstructor(long.class, int.class); k.setAccessible(true);
            head = k.newInstance(hp, 1);
            getPose = c.getMethod("getPose", sp, sp, long.class);
            Object pose = getPose.invoke(null, head, raw, System.nanoTime());
            mPos = pose.getClass().getMethod("getPosition");
            mOri = pose.getClass().getMethod("getOrientation");
            String[] n = {"getX", "getY", "getZ", "getW"};
            Object o = mOri.invoke(pose), p = mPos.invoke(pose);
            for (int i = 0; i < 4; i++) mXyzw[i] = o.getClass().getMethod(n[i]);
            for (int i = 0; i < 3; i++) mPxyz[i] = p.getClass().getMethod(n[i]);
            ok = true;
            why = "ok";
            Log.i(TAG, "RAWSPACE ready");
            return true;
        } catch (Throwable t) {
            why = "init failed: " + t;
            Log.w(TAG, "RAWSPACE init failed", t);
            return false;
        }
    }

    /** Head in RAW at monotonic time ns -> out7 (qx qy qz qw px py pz), or false. */
    boolean headRaw(long ns, float[] out7) {
        try {
            Object pose = getPose.invoke(null, head, raw, ns);
            Object o = mOri.invoke(pose), p = mPos.invoke(pose);
            for (int i = 0; i < 4; i++) out7[i] = (Float) mXyzw[i].invoke(o);
            for (int i = 0; i < 3; i++) out7[4 + i] = (Float) mPxyz[i].invoke(p);
            float n = out7[0] * out7[0] + out7[1] * out7[1] + out7[2] * out7[2] + out7[3] * out7[3];
            return n > 0.9f && n < 1.1f;   // NaN / no data fails this
        } catch (Throwable t) { return false; }
    }

    final float[] hr = new float[7], hs = new float[7];

    /** Take one sample (head in both spaces 30 ms ago) and fold it into the transform. Any thread. */
    void sample() {
        if (!ok) return;
        long t = System.nanoTime() - 30_000_000L;
        if (!headRaw(t, hr) || !HeadTracker.poseAt(t, hs)) return;
        // T = R * S^-1 : q = qr * conj(qs), p = pr - q * ps
        float[] qs = {-hs[0], -hs[1], -hs[2], hs[3]};
        float[] q = qmul(hr, 0, qs, 0);
        normalize(q);
        float[] rp = Pool.qrot(q, 0, hs[4], hs[5], hs[6]);
        float[] p = {hr[4] - rp[0], hr[5] - rp[1], hr[6] - rp[2]};
        synchronized (this) {
            if (q[0] * tq[0] + q[1] * tq[1] + q[2] * tq[2] + q[3] * tq[3] < 0) { q[0] = -q[0]; q[1] = -q[1]; q[2] = -q[2]; q[3] = -q[3]; }
            float dp = (float) Math.sqrt(sq(p[0] - tp[0]) + sq(p[1] - tp[1]) + sq(p[2] - tp[2]));
            float dot = Math.min(1f, Math.abs(q[0] * tq[0] + q[1] * tq[1] + q[2] * tq[2] + q[3] * tq[3]));
            float dd = (float) Math.toDegrees(2 * Math.acos(dot));
            lastErrPos = dp; lastErrDeg = dd;
            // first sample or a real re-anchor (>15 cm / 5 deg): snap; otherwise smooth out sampling jitter
            float a = (!valid || dp > 0.15f || dd > 5f) ? 1f : 0.1f;
            if (valid && a == 1f) jumps++;
            for (int i = 0; i < 3; i++) tp[i] += (p[i] - tp[i]) * a;
            for (int i = 0; i < 4; i++) tq[i] += (q[i] - tq[i]) * a;
            normalize(tq);
            valid = true;
            samples++;
        }
    }

    /** Window pose p7 (px py pz qx qy qz qw, RAW) -> stationary, in place. */
    void toStationary(float[] p7) {
        if (!valid) return;
        float[] q, p;
        synchronized (this) { q = new float[]{-tq[0], -tq[1], -tq[2], tq[3]}; p = tp.clone(); }
        float[] pos = Pool.qrot(q, 0, p7[0] - p[0], p7[1] - p[1], p7[2] - p[2]);
        float[] ori = qmul(q, 0, p7, 3);
        normalize(ori);
        System.arraycopy(pos, 0, p7, 0, 3);
        System.arraycopy(ori, 0, p7, 3, 4);
    }

    String info() {
        synchronized (this) {
            return !ok ? "raw: " + why : String.format("raw->stat T p(%.3f %.3f %.3f) yaw %.1f deg n=%d jumps=%d jitter %.1f cm %.2f deg",
                    tp[0], tp[1], tp[2], Math.toDegrees(2 * Math.atan2(tq[1], tq[3])), samples, jumps, lastErrPos * 100, lastErrDeg);
        }
    }

    static float sq(float v) { return v * v; }

    static float[] qmul(float[] a, int ao, float[] b, int bo) {
        float ax = a[ao], ay = a[ao + 1], az = a[ao + 2], aw = a[ao + 3];
        float bx = b[bo], by = b[bo + 1], bz = b[bo + 2], bw = b[bo + 3];
        return new float[]{aw * bx + ax * bw + ay * bz - az * by, aw * by - ax * bz + ay * bw + az * bx,
                           aw * bz + ax * by - ay * bx + az * bw, aw * bw - ax * bx - ay * by - az * bz};
    }

    static void normalize(float[] q) {
        float n = (float) Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (n > 0) for (int i = 0; i < 4; i++) q[i] /= n;
    }
}
