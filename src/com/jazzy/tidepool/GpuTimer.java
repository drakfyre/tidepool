package com.jazzy.tidepool;

import android.opengl.GLES30;

/**
 * GPU time per render pass (GL_EXT_disjoint_timer_query), averaged and logged with the FPS line.
 * Passes are timed one after another (time-elapsed queries can't nest); results are read a few
 * frames later so the CPU never waits on the GPU.
 */
class GpuTimer {
    static final int TIME_ELAPSED = 0x88BF, GPU_DISJOINT = 0x8FBB;
    static final String[] NAMES = {"water", "fish", "galaxy", "tiles", "parts", "heightmap", "camera"};
    static final int P = NAMES.length, RING = 4;
    final int[] q = new int[RING * P];
    final boolean[] used = new boolean[RING * P];
    final double[] sum = new double[P];
    int frames = 0, slot = 0, cur = -1;
    boolean ok;
    volatile boolean on = false;   // off by default (a resident app): --ez gputime true

    void init() {
        String ext = GLES30.glGetString(GLES30.GL_EXTENSIONS);
        ok = ext != null && ext.contains("GL_EXT_disjoint_timer_query");
        if (ok) GLES30.glGenQueries(q.length, q, 0);
        java.util.Arrays.fill(used, false);
    }

    /** Call at the start of a frame: collect the results of the oldest ring slot. */
    void frame() {
        if (!ok || !on) return;
        slot = (slot + 1) % RING;
        int[] r = new int[1];
        boolean any = false;
        for (int p = 0; p < P; p++) {
            int i = slot * P + p;
            if (!used[i]) continue;
            GLES30.glGetQueryObjectuiv(q[i], GLES30.GL_QUERY_RESULT_AVAILABLE, r, 0);
            if (r[0] == 0) continue;
            GLES30.glGetQueryObjectuiv(q[i], GLES30.GL_QUERY_RESULT, r, 0);
            sum[p] += (r[0] & 0xffffffffL) / 1e6;
            used[i] = false; any = true;
        }
        if (any) frames++;
        GLES30.glGetIntegerv(GPU_DISJOINT, r, 0);   // reading it clears the flag
    }

    /** Start timing pass p (ends the previous one). Several begin() calls for the same pass in one
     *  frame (left + right eye) need separate slots, so passes are timed once per frame on eye 0 only. */
    void begin(int p) {
        if (!ok || !on) return;
        end();
        int i = slot * P + p;
        if (used[i]) return;   // still pending from RING frames ago: skip this one
        GLES30.glBeginQuery(TIME_ELAPSED, q[i]);
        used[i] = true; cur = p;
    }

    void end() {
        if (!ok || cur < 0) return;
        GLES30.glEndQuery(TIME_ELAPSED);
        cur = -1;
    }

    /** "water 3.10 fish 0.80 ... total X ms/frame" (both eyes = 2x the eye-0 figure), then reset. */
    String report() {
        if (!ok) return "gpu timer n/a";
        if (!on) return "gpu timer off (--ez gputime true)";
        if (frames == 0) return "gpu: no samples";
        StringBuilder sb = new StringBuilder("gpu ms/frame (x2 eyes):");
        double tot = 0;
        for (int p = 0; p < P; p++) {
            double ms = sum[p] / frames * (p >= 5 ? 1 : 2);
            tot += ms;
            sb.append(String.format(" %s %.2f", NAMES[p], ms));
            sum[p] = 0;
        }
        sb.append(String.format(" total %.2f", tot));
        frames = 0;
        return sb.toString();
    }
}
