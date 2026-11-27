package com.jazzy.tidepool;

import android.opengl.GLES30;
import android.opengl.Matrix;

import java.util.ArrayList;
import java.util.Random;

/**
 * The sea behind the glass when Fathom isn't in passthrough: fish swimming in real 3D behind the
 * panel (window metres, z < 0). The panel's off-axis frustum is the window frame, so fish swim in
 * from beyond its edges and out again; nothing bounces off the sides. A tap on the water or a tile
 * splashing down startles the fish nearby.
 */
public class Aquarium {
    // kind: 0 schooling glassfish, 1 clownfish, 2 yellow tang, 3 blue tang, 4 pink "Jazzy" fish, 5 big grouper (far)
    static final float[][] KIND = {
        // len, heightK, widthK, speed, finK, zNear, zFar
        {0.045f, 0.80f, 1.0f, 0.10f, 0.8f, -0.15f, -1.2f},
        {0.075f, 1.15f, 1.1f, 0.05f, 1.0f, -0.12f, -0.8f},
        {0.100f, 1.90f, 0.8f, 0.06f, 1.0f, -0.18f, -1.2f},
        {0.110f, 1.40f, 0.9f, 0.065f, 1.0f, -0.18f, -1.3f},
        {0.130f, 1.20f, 1.0f, 0.05f, 1.8f, -0.15f, -0.9f},
        {0.600f, 1.00f, 1.1f, 0.08f, 1.0f, -2.2f, -3.2f},
    };
    // main colour, belly colour, fin colour per kind
    static final float[][] COL = {
        {0.55f, 0.70f, 0.85f,  0.90f, 0.95f, 1.00f,  0.70f, 0.85f, 0.95f},
        {1.00f, 0.42f, 0.06f,  1.00f, 0.55f, 0.20f,  1.00f, 0.45f, 0.10f},
        {1.00f, 0.86f, 0.10f,  1.00f, 0.92f, 0.35f,  1.00f, 0.88f, 0.20f},
        {0.10f, 0.32f, 0.95f,  0.25f, 0.50f, 1.00f,  1.00f, 0.85f, 0.12f},
        {1.00f, 0.45f, 0.75f,  1.00f, 0.75f, 0.90f,  0.80f, 0.60f, 1.00f},
        {0.30f, 0.38f, 0.45f,  0.55f, 0.60f, 0.62f,  0.30f, 0.36f, 0.42f},
    };

    static class Fish {
        int kind;
        float x, y, z, dir = 1, speed, seed, phase;
        float fx, fy, fz;          // startle velocity (decays)
        float hx = 1, hy, hz;      // smoothed heading
        float len, sizeJ;
        Fish leader;               // school member: follows the leader at an offset
        float wx = 1e9f, wy, wz;   // where it last left a wake point in the galaxy
        final ArrayList<float[]> trail = new ArrayList<>();   // its wake points in the galaxy
        int id;                    // stable wake id (0..15) of a fish that makes wakes (singles + school leaders)
        float ox, oy, oz;
    }

    final ArrayList<Fish> fish = new ArrayList<>();
    Pool pool;

    // wakes in the galaxy: fish passing through leave points (x, y, z, time) + (heading, radius); the
    // galaxy's vertex shader pushes and swirls stars near fresh ones, and they drift back as the wake fades
    static final int WAKES = 96, LIVE = 16;
    final float[] live = new float[LIVE * 4], liveD = new float[LIVE * 4];
    int liveN = 0;
    final float[] wake = new float[WAKES * 4], wakeD = new float[WAKES * 4];
    int wakeNext = 0;
    static final float GAL_X = 0, GAL_Y = 0, GAL_Z = -0.42f, GAL_R = 0.33f;
    volatile float refr = 0.065f;   // how much the water bends the fish (same as the sea backdrop); tune --ef fish_refr F
    final Random rnd = new Random();
    int prog;
    Pool.Mesh mesh;
    float W = 0.9f, H = 0.56f, ex = 0, ey = 0, ez = 0.9f;

    void init() {
        prog = Pool.program(FISH_VS, FISH_FS);
        mesh = Pool.Mesh.indexed(fishMesh(), 8);
        if (fish.isEmpty()) {
            int[] counts = {0, 3, 2, 2, 2, 1};
            for (int k = 1; k < counts.length; k++) for (int i = 0; i < counts[k]; i++) fish.add(newFish(k, true));
            for (int s = 0; s < 2; s++) school(12, true);
            int c = 0;
            for (Fish f : fish) if (f.leader == null) f.id = Math.min(LIVE - 1, c++);
        }
    }

    Fish newFish(int kind, boolean anywhere) {
        Fish f = new Fish();
        f.kind = kind;
        f.seed = rnd.nextFloat() * 100;
        f.phase = rnd.nextFloat() * 6.28f;
        f.sizeJ = 0.85f + rnd.nextFloat() * 0.3f;
        f.len = KIND[kind][0] * f.sizeJ;
        respawn(f, anywhere);
        return f;
    }

    void school(int n, boolean anywhere) {
        Fish lead = newFish(0, anywhere);
        lead.len = 0; // the leader is invisible; it just steers
        fish.add(lead);
        for (int i = 0; i < n; i++) {
            Fish m = newFish(0, false);
            m.leader = lead;
            m.ox = (rnd.nextFloat() - 0.5f) * 0.22f; m.oy = (rnd.nextFloat() - 0.5f) * 0.10f; m.oz = (rnd.nextFloat() - 0.5f) * 0.14f;
            m.x = lead.x + m.ox; m.y = lead.y + m.oy; m.z = lead.z + m.oz;
            fish.add(m);
        }
    }

    /** Half-width / half-height of what the panel shows at depth z (z < 0), from the cyclopean eye. */
    float halfW(float z) { return (W / 2 + Math.abs(ex)) * (ez - z) / ez; }
    float halfH(float z) { return (H / 2 + Math.abs(ey)) * (ez - z) / ez; }

    void respawn(Fish f, boolean anywhere) {
        float[] k = KIND[f.kind];
        f.z = k[5] + (k[6] - k[5]) * rnd.nextFloat();
        f.dir = rnd.nextBoolean() ? 1 : -1;
        f.speed = k[3] * (0.75f + rnd.nextFloat() * 0.5f);
        float hw = halfW(f.z) + f.len + 0.05f;
        f.x = anywhere ? (rnd.nextFloat() * 2 - 1) * hw : -f.dir * hw;
        f.y = (rnd.nextFloat() * 2 - 1) * halfH(f.z) * 0.8f;
        f.fx = f.fy = f.fz = 0;
        f.hx = f.dir; f.hy = 0; f.hz = 0;
    }

    void step(float dt, float t, float W, float H, float[] ce) {
        liveN = 0;
        this.W = W; this.H = H; ex = ce[0]; ey = ce[1]; ez = Math.max(0.2f, ce[2]);
        for (Fish f : fish) {
            float vx, vy, vz;
            if (f.leader != null) {
                Fish l = f.leader;
                float wob = (float) Math.sin(t * 0.8f + f.seed);
                float tx = l.x + f.ox + wob * 0.01f, ty = l.y + f.oy + (float) Math.cos(t * 0.7f + f.seed) * 0.008f, tz = l.z + f.oz;
                vx = (tx - f.x) * 2.5f + l.dir * l.speed; vy = (ty - f.y) * 2.5f; vz = (tz - f.z) * 2.5f;
                if (Math.abs(tx - f.x) > 0.6f) { f.x = tx; f.y = ty; f.z = tz; }   // leader respawned: jump along
            } else {
                vx = f.dir * f.speed;
                vy = f.speed * 0.18f * (float) Math.sin(t * 0.31f + f.seed);
                vz = f.speed * 0.12f * (float) Math.sin(t * 0.23f + f.seed * 1.7f);
                // keep within the visible depth/height band so they come back into view
                float[] k = KIND[f.kind];
                if (f.z > k[5]) vz -= 0.05f; if (f.z < k[6]) vz += 0.05f;
                float hh = halfH(f.z) * 0.85f;
                if (f.y > hh) vy -= 0.03f; if (f.y < -hh) vy += 0.03f;
            }
            vx += f.fx; vy += f.fy; vz += f.fz;
            float decay = (float) Math.exp(-dt * 1.6f);
            f.fx *= decay; f.fy *= decay; f.fz *= decay;
            f.x += vx * dt; f.y += vy * dt; f.z += vz * dt;
            if (f.z > -0.06f) f.z = -0.06f;
            // heading turns toward the velocity
            float sp = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
            if (sp > 1e-4f) {
                float a = 1 - (float) Math.exp(-dt * 5);
                f.hx += (vx / sp - f.hx) * a; f.hy += (vy / sp * 0.6f - f.hy) * a; f.hz += (vz / sp - f.hz) * a;
            }
            float base = KIND[f.kind][3];
            f.phase += dt * (6 + 10 * sp / Math.max(0.02f, base)) * (f.kind == 5 ? 0.35f : 1);
            if (f.leader == null && f.x * f.dir > halfW(f.z) + f.len + 0.08f) respawn(f, false);
            // swimming through the galaxy: one wake per fish, or ONE big soft wake per school (its leader)
            boolean schoolLead = f.kind == 0 && f.leader == null;
            if (f.leader == null && (f.len > 0 || schoolLead)) {
                float wr = schoolLead ? 0.11f : Math.max(0.05f, f.len);
                float gx = f.x - GAL_X, gy = f.y - GAL_Y, gz = f.z - GAL_Z;
                float gd = (float) Math.sqrt(gx * gx + gy * gy + gz * gz) / (GAL_R + wr);
                float hl = (float) Math.sqrt(f.hx * f.hx + f.hy * f.hy + f.hz * f.hz) + 1e-5f;
                int id = f.id;
                live[id * 4] = f.x; live[id * 4 + 1] = f.y; live[id * 4 + 2] = f.z; live[id * 4 + 3] = wr;
                liveD[id * 4] = liveD[id * 4 + 1] = liveD[id * 4 + 2] = 0;   // weight 0 = not in the galaxy
                if (gd < 1) {
                    float wgt = Math.min(1, (1 - gd) / 0.25f);   // fades in/out at the galaxy's edge
                    wgt = wgt * wgt * (3 - 2 * wgt);
                    float k = Math.max(0.01f, wgt) / hl;           // heading * weight (shader splits them)
                    liveD[id * 4] = f.hx * k; liveD[id * 4 + 1] = f.hy * k; liveD[id * 4 + 2] = f.hz * k;   // the bow wave
                    float mx = f.x - f.wx, my = f.y - f.wy, mz = f.z - f.wz;
                    if (mx * mx + my * my + mz * mz > wr * wr * 0.16f) {   // trail: close enough to blend smoothly
                        f.wx = f.x; f.wy = f.y; f.wz = f.z;
                        f.trail.add(new float[]{f.x, f.y, f.z, t, f.hx * k, f.hy * k, f.hz * k, wr});
                        wakeNext++;
                    }
                } else f.wx = 1e9f;
                int old = 0;
                while (old < f.trail.size() && t - f.trail.get(old)[3] > 3) old++;
                if (old > 0) f.trail.subList(0, old).clear();
            }
        }
        // pack the trails grouped by fish (the shader handles one fish at a time: no per-fish arrays on the GPU)
        int n = 0;
        liveN = 0;
        for (Fish f : fish) {
            if (f.leader != null || (f.len == 0 && f.kind != 0)) continue;
            int start = n;
            for (int k = Math.max(0, f.trail.size() - (WAKES - n)); k < f.trail.size() && n < WAKES; k++) {
                float[] p = f.trail.get(k);
                System.arraycopy(p, 0, wake, n * 4, 4); System.arraycopy(p, 4, wakeD, n * 4, 4); n++;
            }
            liveD[f.id * 4 + 3] = start + n * 128f;       // this fish's trail range [start, end)
            boolean active = n > start || liveD[f.id * 4] != 0 || liveD[f.id * 4 + 1] != 0 || liveD[f.id * 4 + 2] != 0;
            if (active) liveN = Math.max(liveN, f.id + 1);   // no fish in the galaxy -> the star shader skips the loop
        }
    }

    /** Something hit the water at (x, y) on the glass: nearby fish dart away. */
    void startle(float x, float y, float strength) {
        int n = 0;
        for (Fish f : fish) {
            if (f.len == 0 || f.z < -1.0f) continue;
            float dx = f.x - x, dy = f.y - y, dz = f.z * 0.4f;   // fish further back care less
            float d = (float) Math.sqrt(dx * dx + dy * dy + dz * dz) + 1e-3f;
            float r = 0.14f + 0.06f * strength;
            if (d > r) continue;
            float k = strength * 0.45f * (1 - d / r) * (0.7f + 0.6f * rnd.nextFloat());
            f.fx += dx / d * k; f.fy += dy / d * k * 0.7f; f.fz -= k * 0.5f;
            f.phase += 1;
            n++;
        }
        android.util.Log.i(LauncherActivity.TAG, "STARTLE " + n + " fish at " + x + ", " + y);
    }

    final float[] model = new float[16], mvp = new float[16];
    final ArrayList<Fish> order = new ArrayList<>();
    static final java.util.Comparator<Fish> NEAR_FIRST = (a, b) -> Float.compare(b.z, a.z);

    void draw(float[] vp, float ex, float ey, float ez, float t, float aqua, float seaC, float seaS, float W, float H, float bevel) {
        if (aqua <= 0.01f) return;
        GLES30.glUseProgram(prog);
        int uModel = Pool.U(prog, "uModel");
        int uShape = Pool.U(prog, "uShape"), uPhase = Pool.U(prog, "uPhase");
        int uKind = Pool.U(prog, "uKind"), uC1 = Pool.U(prog, "uC1");
        int uC2 = Pool.U(prog, "uC2"), uFin = Pool.U(prog, "uFin");
        int uSeed = Pool.U(prog, "uSeed");
        GLES30.glUniform3f(Pool.U(prog, "uEye"), ex, ey, ez);
        GLES30.glUniform1f(Pool.U(prog, "uTime"), t);
        GLES30.glUniform2f(Pool.U(prog, "uSeaRot"), seaC, seaS);
        GLES30.glUniformMatrix4fv(Pool.U(prog, "uVP"), 1, false, vp, 0);
        GLES30.glUniform1f(Pool.U(prog, "uFishRefr"), refr);
        if (pool != null) pool.bindHm(prog);
        GLES30.glUniform3f(Pool.U(prog, "uFrame"), W / 2, H / 2, bevel);
        GLES30.glUniform1f(Pool.U(prog, "uAlpha"), Math.min(1, aqua));
        GLES30.glEnable(GLES30.GL_DEPTH_TEST);
        GLES30.glDepthMask(true);
        boolean blend = aqua < 0.999f;
        if (blend) { GLES30.glEnable(GLES30.GL_BLEND); GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA); }
        order.clear();
        for (Fish f : fish) if (f.len > 0) order.add(f);
        java.util.Collections.sort(order, NEAR_FIRST);
        for (Fish f : order) {
            float hw = halfW(f.z) + f.len;
            if (Math.abs(f.x) > hw + 0.05f) continue;   // off the window entirely
            float[] k = KIND[f.kind];
            Matrix.setIdentityM(model, 0);
            Matrix.translateM(model, 0, f.x, f.y, f.z);
            float yaw = (float) Math.toDegrees(Math.atan2(-f.hz, f.hx));
            float hor = (float) Math.sqrt(f.hx * f.hx + f.hz * f.hz);
            float pitch = (float) Math.toDegrees(Math.atan2(f.hy, Math.max(1e-3f, hor)));
            Matrix.rotateM(model, 0, yaw, 0, 1, 0);
            Matrix.rotateM(model, 0, pitch, 0, 0, 1);
            Matrix.scaleM(model, 0, f.len, f.len, f.len);
            Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
            GLES30.glUniformMatrix4fv(uModel, 1, false, model, 0);
            GLES30.glUniform3f(uShape, k[1], k[2], k[4]);
            GLES30.glUniform1f(uPhase, f.phase);
            GLES30.glUniform1f(uKind, f.kind);
            GLES30.glUniform1f(uSeed, f.seed);
            float[] c = COL[f.kind];
            GLES30.glUniform3f(uC1, c[0], c[1], c[2]);
            GLES30.glUniform3f(uC2, c[3], c[4], c[5]);
            GLES30.glUniform3f(uFin, c[6], c[7], c[8]);
            mesh.draw();
        }
        if (blend) GLES30.glDisable(GLES30.GL_BLEND);
    }

    // ---------------------------------------------------------------- mesh
    /** Fish along +x (nose at +0.5, tail tip at -0.5), length 1. pos, normal, uv: uv.x 0 nose..1 tail,
     *  uv.y = height fraction on the body (-1..1), or 3 on fins. */
    static float body(float x) {   // half-height of the body at x (body spans 0.5 .. -0.22)
        float u = (0.5f - x) / 0.72f;
        if (u <= 0) return 0.004f;
        if (u >= 1) return 0.03f;
        return 0.004f + 0.17f * (float) Math.pow(Math.sin(Math.PI * Math.pow(u, 0.7)), 0.85) + 0.026f * u;
    }

    static float[] fishMesh() {
        ArrayList<Float> o = new ArrayList<>();
        int NS = 32, NA = 14;   // fine enough that the water can bend them smoothly
        float wk = 0.42f;
        for (int i = 0; i < NS; i++) {
            float x0 = 0.5f - 0.72f * i / NS, x1 = 0.5f - 0.72f * (i + 1) / NS;
            float h0 = body(x0), h1 = body(x1);
            for (int j = 0; j < NA; j++) {
                double a0 = 2 * Math.PI * j / NA, a1 = 2 * Math.PI * (j + 1) / NA;
                float[][] q = {ring(x0, h0, wk, a0), ring(x0, h0, wk, a1), ring(x1, h1, wk, a1), ring(x1, h1, wk, a0)};
                for (int v : new int[]{0, 1, 2, 0, 2, 3}) for (float f : q[v]) o.add(f);
            }
        }
        // nose cap
        // tail fin (forked), double-sided via gl_FrontFacing
        fin(o, -0.20f, 0.03f, -0.5f, 0.21f, -0.40f, 0f);
        fin(o, -0.20f, 0.03f, -0.40f, 0f, -0.20f, -0.03f);
        fin(o, -0.20f, -0.03f, -0.40f, 0f, -0.5f, -0.21f);
        // dorsal fin
        fin(o, 0.20f, body(0.20f) - 0.01f, -0.10f, body(-0.10f) - 0.01f, -0.02f, body(-0.02f) + 0.11f);
        fin(o, 0.20f, body(0.20f) - 0.01f, -0.02f, body(-0.02f) + 0.11f, 0.12f, body(0.12f) + 0.07f);
        // belly (anal) fin
        fin(o, 0.0f, -body(0.0f) + 0.01f, -0.14f, -body(-0.14f) + 0.01f, -0.10f, -body(-0.10f) - 0.07f);
        // pectoral fins, one each side, angled out
        pec(o, 1); pec(o, -1);
        float[] out = new float[o.size()];
        for (int i = 0; i < out.length; i++) out[i] = o.get(i);
        return out;
    }

    static float[] ring(float x, float h, float wk, double a) {
        float s = (float) Math.sin(a), c = (float) Math.cos(a);
        float y = h * s, z = h * wk * c;
        float nx = 0.15f * (x > 0 ? 1 : -0.3f), ny = s / Math.max(h, 1e-3f), nz = c / Math.max(h * wk, 1e-3f);
        float l = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        return new float[]{x, y, z, nx / l, ny / l, nz / l, (0.5f - x), s};
    }

    /** A flat fin triangle, subdivided (N x N) so the water's refraction bends it smoothly instead of tearing it. */
    static void fin(ArrayList<Float> o, float x0, float y0, float x1, float y1, float x2, float y2) {
        final int N = 5;
        for (int i = 0; i < N; i++) for (int j = 0; j < N - i; j++) {
            finV(o, x0, y0, x1, y1, x2, y2, i, j, N); finV(o, x0, y0, x1, y1, x2, y2, i + 1, j, N); finV(o, x0, y0, x1, y1, x2, y2, i, j + 1, N);
            if (j < N - i - 1) {
                finV(o, x0, y0, x1, y1, x2, y2, i + 1, j, N); finV(o, x0, y0, x1, y1, x2, y2, i + 1, j + 1, N); finV(o, x0, y0, x1, y1, x2, y2, i, j + 1, N);
            }
        }
    }

    static void finV(ArrayList<Float> o, float x0, float y0, float x1, float y1, float x2, float y2, int i, int j, int n) {
        float a = (float) i / n, b = (float) j / n, x = x0 + (x1 - x0) * a + (x2 - x0) * b, y = y0 + (y1 - y0) * a + (y2 - y0) * b;
        o.add(x); o.add(y); o.add(0f); o.add(0f); o.add(0f); o.add(1f); o.add(0.5f - x); o.add(3f);
    }

    static void pec(ArrayList<Float> o, float side) {
        float x0 = 0.24f, y0 = -0.04f, zb = 0.07f * side;
        float[][] v = {{x0, y0, zb}, {x0 - 0.06f, y0 + 0.01f, zb}, {x0 - 0.16f, y0 - 0.05f, zb + 0.06f * side}};
        for (float[] p : v) { o.add(p[0]); o.add(p[1]); o.add(p[2]); o.add(0f); o.add(1f); o.add(0f); o.add(0.5f - p[0]); o.add(3f); }
    }

    // ---------------------------------------------------------------- shaders
    static final String FISH_VS =
        "#version 300 es\n" +
        "layout(location=0) in vec3 aPos; layout(location=1) in vec3 aNrm; layout(location=2) in vec2 aUV;\n" +
        "uniform mat4 uVP, uModel; uniform vec3 uShape, uEye; uniform float uPhase, uKind, uTime, uFishRefr;\n" +
        "uniform highp sampler2D uHm; uniform vec2 uHmK;\n" +
        "out vec3 vW, vN, vL; out vec2 vUV;\n" +
        "void main(){ vec3 p = aPos;\n" +
        "  bool fin = aUV.y > 1.5;\n" +
        "  p.y *= (fin && p.x < -0.15) ? mix(1., uShape.z, 0.6) : uShape.x;\n" +        // tall bodies; long-finned tails
        "  if (fin && p.x > -0.15 && abs(p.y) > 0.1) p.y += sign(p.y)*(uShape.z - 1.)*0.06;\n" + // bigger dorsal/anal fins
        "  if (fin && p.x < -0.15) p.x = -0.2 + (p.x + 0.2)*mix(1., uShape.z, 0.7);\n" +
        "  p.z *= fin ? 1. : uShape.y;\n" +
        "  vL = p;\n" +
        "  float back = clamp((0.35 - p.x)/0.85, 0., 1.);\n" +                           // swim wiggle: grows toward the tail
        "  p.z += sin(uPhase - p.x*6.0) * 0.09 * back*back;\n" +
        "  if (fin && p.x > -0.15) p.z += sin(uPhase*1.7 + p.x*9.)*0.015*(uShape.z - 0.5);\n" +   // fins flutter
        "  vec4 w = uModel*vec4(p, 1.); vW = w.xyz; vN = mat3(uModel)*aNrm; vUV = aUV;\n" +
        // seen through the moving water: the eye ray crosses the surface at g, the surface slope there bends
        // it (same rule as the sea backdrop: ray + slope*uRefr), so the fish appears shifted by -slope*refr*depth.
        // (This used to be multiplied again by (eye+depth)/eye: ~1.2x for near fish but ~4x for the big grouper
        // 2-3 m back, which is why it looked double-distorted.) Far fish also see a SMOOTHED slope: their two
        // eye rays cross the glass centimetres apart, so fine ripples would bend each eye's image differently
        // (a double image) and alias between the big fish's vertices.
        "  vec3 wp = w.xyz; float s = max(-wp.z, 0.);\n" +
        "  vec2 g = (uEye + (wp - uEye)*(uEye.z/(uEye.z - wp.z))).xy;\n" +
        "  float e = 0.0015 + 0.004*s, lod = log2(e/0.001);\n" +
        "  vec2 tc = g*uHmK + 0.5, de = vec2(e*uHmK.x, 0.), dn = vec2(0., e*uHmK.y);\n" +
        "  vec2 sl = vec2(textureLod(uHm, tc+de, lod).r - textureLod(uHm, tc-de, lod).r,\n" +
        "                 textureLod(uHm, tc+dn, lod).r - textureLod(uHm, tc-dn, lod).r) * 0.001 / (2.*e);\n" +
        "  wp.xy -= sl * uFishRefr * s;\n" +
        "  vW = wp; gl_Position = uVP*vec4(wp, 1.); }\n";

    /** Background sea colour toward a direction (window space): shared by the water pane and the fish fog. */
    static final String SEA_GRAD =
        "vec3 seaLevel(vec3 d){ return vec3(d.x, d.y*uSeaRot.x - d.z*uSeaRot.y, d.y*uSeaRot.y + d.z*uSeaRot.x); }\n" +
        "vec3 seaGrad(vec3 d){\n" +
        "  vec3 c = mix(vec3(0.005,0.03,0.08), vec3(0.02,0.20,0.32), smoothstep(-0.7, 0.05, d.y));\n" +
        "  return mix(c, vec3(0.16,0.55,0.66), smoothstep(0.0, 0.85, d.y)); }\n";

    static final String FISH_FS =
        "#version 300 es\nprecision highp float;\n" +
        "in vec3 vW, vN, vL; in vec2 vUV; out vec4 o;\n" +
        "uniform vec3 uEye, uC1, uC2, uFin; uniform float uKind, uAlpha, uTime, uSeed; uniform vec2 uSeaRot; uniform vec3 uFrame;\n" +
        "float hs(vec2 p){ return fract(sin(dot(p, vec2(12.9898,78.233)))*43758.5453); }\n" +
        "float vn(vec2 p){ vec2 i=floor(p), f=fract(p); f=f*f*(3.-2.*f);\n" +
        "  return mix(mix(hs(i),hs(i+vec2(1,0)),f.x), mix(hs(i+vec2(0,1)),hs(i+vec2(1,1)),f.x), f.y); }\n" +
        SEA_GRAD +
        "void main(){\n" +
        "  vec3 n = normalize(vN); if (!gl_FrontFacing) n = -n;\n" +
        "  vec3 V = normalize(uEye - vW);\n" +
        "  bool fin = vUV.y > 1.5; int k = int(uKind + 0.5);\n" +
        "  float x = vL.x, v = vUV.y;\n" +
        "  vec3 c;\n" +
        "  float a = 1.;\n" +
        "  if (fin) { c = uFin; if (k == 4 || k == 0) a = 0.75;\n" +
        "    if (k == 1) c = mix(c, vec3(0.05), smoothstep(0.02, 0.0, abs(length(vL.xy - vec2(-0.2,0.)) - 0.2)));\n" + // clown fin trim
        "  } else {\n" +
        "    c = mix(uC2, uC1, smoothstep(-0.75, 0.3, v));\n" +       // countershading: lighter belly
        "    if (k == 1) {\n" +                                       // clownfish: three white bands, black edges
        "      float b = min(min(abs(x - 0.28), abs(x - 0.02)*0.8), abs(x + 0.19)*1.3);\n" +
        "      c = mix(c, vec3(0.05), smoothstep(0.075, 0.062, b)); c = mix(c, vec3(1.), smoothstep(0.058, 0.048, b)); }\n" +
        "    if (k == 2) c = mix(c, vec3(1.), smoothstep(0.02, 0.0, abs(x + 0.19)) * 0.8);\n" +   // tang's white spine
        "    if (k == 3) { float s = abs(v - (0.25 + 0.6*(x - 0.05))) ; c = mix(c, vec3(0.02,0.02,0.08), smoothstep(0.22, 0.12, s)*smoothstep(-0.2, -0.05, x)*smoothstep(0.38, 0.2, x)); }\n" +
        "    if (k == 4) { float g = hs(floor(vL.xy*90.) + uSeed); c += vec3(1.,0.9,1.) * step(0.94, g) * (0.5 + 0.5*sin(uTime*4. + g*60.)) * 0.6; }\n" + // sparkly scales
        "    if (k == 5) c *= 0.85 + 0.3*vn(vL.xy*30. + uSeed);\n" + // mottled grouper
        "    if (k == 0) c += vec3(0.3,0.5,0.6) * pow(1. - abs(dot(n, V)), 2.) * 0.8;\n" +      // silvery sheen
        "    vec2 e = vec2(x - 0.37, vL.y - 0.035);\n" +              // eye
        "    float er = length(e);\n" +
        "    c = mix(c, vec3(0.02), smoothstep(0.032, 0.026, er));\n" +
        "    c = mix(c, vec3(1.), smoothstep(0.011, 0.006, length(e - vec2(0.008, 0.01))));\n" +
        "  }\n" +
        "  vec3 L = normalize(vec3(-0.3, 1.0, 0.35));\n" +
        "  float diff = 0.45 + 0.55*max(dot(n, L), 0.);\n" +
        "  float spec = fin ? 0. : pow(max(dot(n, normalize(L + V)), 0.), 40.) * 0.35;\n" +
        "  float caus = pow(1. - abs(vn(vW.xz*45. + vec2(uTime*0.6, uTime*0.4))*2. - 1.), 6.) * max(n.y, 0.);\n" +
        "  c = c*diff*vec3(0.85, 0.97, 1.0) + spec + caus*vec3(0.2, 0.35, 0.35);\n" +
        "  float d = distance(vW, uEye);\n" +
        "  c = mix(c, seaGrad(seaLevel(normalize(vW - uEye))), 1. - exp(-max(d - 0.7, 0.)*0.6));\n" +   // haze with distance
        // seen through the crystal bevel at the panel's edge: frosted into the sea + the frame's aqua glow
        "  vec2 g = (uEye + (vW - uEye)*(uEye.z/(uEye.z - vW.z))).xy;\n" +
        "  vec2 ed = uFrame.xy - abs(g); float dm = min(ed.x, ed.y);\n" +
        "  if (dm < uFrame.z) c = mix(c, seaGrad(seaLevel(normalize(vW - uEye))), 0.55) + vec3(0.35,0.92,1.0)*0.12;\n" +
        "  a *= uAlpha; o = vec4(c*a, a); }\n";
}
