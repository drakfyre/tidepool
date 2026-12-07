package com.jazzy.tidepool;

import android.graphics.Bitmap;
import android.opengl.EGL14;
import android.opengl.GLES30;
import android.opengl.GLSurfaceView;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.os.SystemClock;
import android.util.Log;

import com.example.stereowindow.HeadTracker;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Tidepool's renderer. Same stereo set-up as Stereo Window: window coordinates in metres, the glass
 * is z = 0, the viewer at +z, one off-axis frustum per eye through the real (head-tracked) panel.
 * Layers: the water on the glass (refracted passthrough, or the sea when not in passthrough, + crystal
 * bevel), the fish (Aquarium) and the galaxy behind it,
 * and the app tiles on a rolodex drum whose front row floats just out of the water.
 */
public class Pool implements GLSurfaceView.Renderer {
    static final String TAG = LauncherActivity.TAG;
    LauncherActivity act;

    // ---------------------------------------------------------------- window + head (from Stereo Window)
    final float[] realWin = new float[7];
    volatile float realW = 0, realH = 0;
    volatile boolean haveReal = false;
    float ipd = 0.063f, dist = 0.9f, widthM = 0.9f;
    final float[] pose = new float[28];
    int lastFlags = 0;
    String headInfo = "";

    /** Smallest window size we believe: Horizon reports placeholders (0.1 x 0.1 m, even 0.0007 m) before a
     *  window is really placed. A tiny width once made pitch negative and froze the app (ANR, 2026-11-27). */
    static final float MIN_REAL_W = 0.11f;

    void setWindow(float[] p7, float w, float h) {
        if (!(w > MIN_REAL_W && h > 0.05f && w < 20 && h < 20)) return;   // placeholder / garbage: keep the last good pose
        System.arraycopy(p7, 0, realWin, 0, 7);
        realW = w; realH = h; haveReal = true;
    }

    // ---------------------------------------------------------------- GL state
    int w = 1, h = 1, bw = 1, bh = 1;
    int ptProg, oesProg, frostProg, tileProg, partProg, partVao, partVbo, hmProg;
    int hmFbo, hmTex, hmW = 0, hmH = 0;
    float hmHalfX = 0.45f, hmHalfY = 0.3f;
    volatile int skip = 0;   // debug: bit mask of passes NOT drawn (1 water, 2 fish, 4 galaxy, 8 tiles, 16 parts); --ei skip N
    double cpuMs = 0; int cpuN = 0;
    CamFeed cam;
    int oesTex, clearFbo, clearTex;
    static final int CLEAR_RES = 1024;
    boolean camValid = false;
    final float[] texM = new float[16], frostHead = new float[7];
    boolean frostHeadValid = false;
    String camTiming = "";
    Mesh particles, quad, tile, tileWide, back, backWide;
    static final float SIZE_K = 0.78f;   // tile size / column pitch
    final long start = SystemClock.uptimeMillis();
    long lastNs = 0;
    float t = 0;

    // ---------------------------------------------------------------- the apps + atlas
    volatile Apps pending;          // set from the loader thread, picked up on the GL thread
    Apps apps;
    int[] atlas = new int[0];

    // ---------------------------------------------------------------- layout / animation
    int cols = 5, rows = 0;
    float pitch = 0.1f, size = 0.08f, drumR = 0.5f, pop = 0.02f, lastW = 0.9f, lastH = 0.56f;
    float scroll = 0, vel = 0, dragVel = 0, lo = 0, hi = 0;
    boolean dragging = false, scrollInit = false;
    float[] hoverAmt = new float[0], pressAmt = new float[0];
    float[] faceAmt = new float[0];   // 0 = on the drum, 1 = pulled out flat facing the window like the centre row (hover / press / launch)
    int hovered = -1, pressed = -1;
    volatile float hoverFx = -1, hoverFy = -1;   // pointer over the panel (fractions), <0 = none
    float riseT0 = -10;                          // entrance: tiles rise out of the water
    int launching = -1;
    float[] prevZ = new float[0];
    float[] wetT0 = new float[0];   // when each tile last came up out of the water (beads run off it)
    int[] tRow = new int[0];
    /** Per tile: position along the drum (in row pitches; rows can be taller than 1) and size factor
     *  (a wide tile alone in its row grows to fill the row's width; Jazzy 2026-11-27). */
    float[] tPos = new float[0], tScale = new float[0];
    float[] rowPos = new float[0];
    String lastGrowSig = "";   // centre of each row along the drum, same units as scroll
    float[] tX = new float[0];
    float[] visHalf = new float[256];   // picking: half-width of each visible tile (local units)   // last frame's z per tile, to catch it crossing the surface
    float launchT0 = 0;
    boolean launchFired = false, launchHold = false, splashed = false;
    float flare = 0;                              // galaxy flare after a launch
    float galYaw = 0.4f, galPitch = 0.15f;
    int tintColor = 0xff8a7cff;
    float tintAmt = 0;
    // last frame's visible tiles (for picking): app index + model matrix; cyclopean eye
    int visN = 0;
    int[] visIdx = new int[256];
    float[][] visModel = new float[256][16];
    final float[] ce = {0, 0, 0.9f};
    volatile boolean shot = false, debug = false;

    // ---------------------------------------------------------------- the sea (not in passthrough)
    final Aquarium aquarium = new Aquarium();
    final GpuTimer gpu = new GpuTimer();
    volatile float aquaTarget = 0;   // 1 = sea behind the glass, 0 = the room (passthrough camera)
    float aqua = 0, aquaWait = 0;    // crossfade 0..1; time spent waiting for a fresh camera frame
    float streamT = 2, streamLeft = 0, streamEmit = 0, sx, sy, sz;   // rising bubble streams
    static final float FLOOR_Y = -0.75f;
    // the sea is levelled to the panel: rotated about x so the (slowly averaged) look at the panel's
    // centre is horizontal, wherever the panel sits; head moves still give full parallax
    final float[] eyeAvg = {0, 0, 0.9f};
    boolean eyeAvgInit = false;
    float seaC = 1, seaS = 0;

    // ripples on the water: x, y (metres on the glass), start time, half-length (spans); strength, scale.
    // Slots 0-9 for tile/tap ripples, 10-15 for the little drip/bubble rings so those never evict the big ones.
    final float[] rip = new float[64], ripP = new float[32];
    int ripNext = 0, ripSmall = 0;
    { for (int i = 0; i < 16; i++) { rip[i * 4 + 2] = -99; ripP[i * 2 + 1] = 1; } }

    void rippleM(float x, float y, float strength) { rippleSpan(x, y, 0, strength, 1); }

    void rippleSpan(float x, float y, float halfLen, float strength, float scale) {
        synchronized (rip) {
            int i = scale < 0.6f ? 10 + ripSmall++ % 6 : ripNext++ % 10;
            rip[i * 4] = x; rip[i * 4 + 1] = y; rip[i * 4 + 2] = t; rip[i * 4 + 3] = halfLen;
            ripP[i * 2] = strength; ripP[i * 2 + 1] = scale;
        }
    }

    // ---------------------------------------------------------------- bubbles + drips
    static final int MAXP = 400;
    final float[] pp = new float[MAXP * 3], pv = new float[MAXP * 3], pl = new float[MAXP], pmax = new float[MAXP], psz = new float[MAXP];
    final int[] ptype = new int[MAXP];
    int pn = 0;
    final java.util.Random rnd = new java.util.Random();
    final FloatBuffer pbuf = ByteBuffer.allocateDirect(MAXP * 24).order(ByteOrder.nativeOrder()).asFloatBuffer();

    void spawn(int type, float x, float y, float z, float vx, float vy, float vz, float life, float sz) {
        if (pn >= MAXP) return;
        int i = pn++;
        pp[i * 3] = x; pp[i * 3 + 1] = y; pp[i * 3 + 2] = z;
        pv[i * 3] = vx; pv[i * 3 + 1] = vy; pv[i * 3 + 2] = vz;
        pl[i] = life; pmax[i] = life; ptype[i] = type; psz[i] = sz;
    }

    /** A tile went into the water: bubbles stream up from its face toward the surface. */
    void bubbles(float x, float y, float z, int n) {
        for (int k = 0; k < n; k++)
            spawn(0, x + (rnd.nextFloat() - .5f) * size * 0.85f, y + (rnd.nextFloat() - .5f) * size * 0.85f,
                  z - rnd.nextFloat() * 0.01f, 0, 0, 0.025f + rnd.nextFloat() * 0.04f, 2.5f, 0.6f + rnd.nextFloat() * 0.9f);
    }

    /** A tile came out of the water: drops run off its edges and fall back in. */
    void drips(float x, float y, float z, int n) {
        for (int k = 0; k < n; k++) {
            float u = rnd.nextFloat() * 4, px, py, hs = size * 0.48f;
            if (u < 1) { px = x - hs + 2 * hs * u; py = y - hs; }
            else if (u < 2) { px = x - hs + 2 * hs * (u - 1); py = y + hs; }
            else if (u < 3) { px = x - hs; py = y - hs + 2 * hs * (u - 2); }
            else { px = x + hs; py = y - hs + 2 * hs * (u - 3); }
            spawn(1, px, py, z - 0.002f, (px - x) * 0.25f, (py - y) * 0.25f, 0.01f + rnd.nextFloat() * 0.03f,
                  1.0f + rnd.nextFloat() * 1.4f, 0.5f + rnd.nextFloat() * 0.6f);
        }
    }

    void stepParticles(float dt) {
        for (int i = 0; i < pn; i++) {
            pl[i] -= dt;
            boolean dead = pl[i] <= 0;
            float x = pp[i * 3], y = pp[i * 3 + 1];
            if (ptype[i] == 2) {           // sea bubble: wobbles upward and away through the window
                pv[i * 3] = 0.008f * (float) Math.sin(t * 5 + i * 1.3f);
                pv[i * 3 + 2] = 0.004f * (float) Math.cos(t * 4 + i * 2.1f);
                pv[i * 3 + 1] += dt * 0.01f;
                if (aqua < 0.05f) dead = true;
            } else if (ptype[i] == 0) {           // bubble: wobbles up to the surface (toward you), pops
                pv[i * 3] = 0.012f * (float) Math.sin(t * 7 + i * 1.3f);
                pv[i * 3 + 1] = 0.012f * (float) Math.cos(t * 6 + i * 2.1f);
                pv[i * 3 + 2] += dt * 0.04f;
                if (pp[i * 3 + 2] >= 0) { dead = true; if (rnd.nextFloat() < 0.3f) rippleSpan(x, y, 0, 0.5f, 0.35f); }
            } else {                       // drop: falls back into the water (away from you)
                pv[i * 3 + 2] -= dt * 0.30f;
                if (pp[i * 3 + 2] <= 0 && pv[i * 3 + 2] < 0) { dead = true; if (rnd.nextFloat() < 0.5f) rippleSpan(x, y, 0, 0.8f, 0.35f); }
            }
            if (dead) {                    // swap-remove
                int j = --pn;
                System.arraycopy(pp, j * 3, pp, i * 3, 3); System.arraycopy(pv, j * 3, pv, i * 3, 3);
                pl[i] = pl[j]; pmax[i] = pmax[j]; ptype[i] = ptype[j]; psz[i] = psz[j];
                i--; continue;
            }
            for (int k = 0; k < 3; k++) pp[i * 3 + k] += pv[i * 3 + k] * dt;
        }
    }

    void drawParticles(float ex, float ey, float ez, float H) {
        if (pn == 0) return;
        pbuf.clear();
        for (int i = 0; i < pn; i++) {
            pbuf.put(pp[i * 3]).put(pp[i * 3 + 1]).put(pp[i * 3 + 2]);
            pbuf.put(ptype[i]).put(pl[i] / pmax[i]).put(psz[i]);
        }
        pbuf.flip();
        GLES30.glUseProgram(partProg);
        GLES30.glUniformMatrix4fv(U(partProg, "uVP"), 1, false, vp, 0);
        GLES30.glUniform3f(U(partProg, "uEye"), ex, ey, ez);
        GLES30.glUniform1f(U(partProg, "uSize"), 0.0026f * bh * ez / H);
        GLES30.glBindVertexArray(partVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, partVbo);
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, pn * 24, pbuf);
        GLES30.glEnable(GLES30.GL_BLEND);
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA);
        GLES30.glEnable(GLES30.GL_DEPTH_TEST);
        GLES30.glDepthMask(false);
        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, pn);
        GLES30.glDepthMask(true);
        GLES30.glDisable(GLES30.GL_BLEND);
    }

    /** Ripple at a window position given as fractions (x right, y down). */
    void ripple(float fx, float fy, float strength) {
        rippleM((fx - 0.5f) * lastW, (0.5f - fy) * lastH, strength);
    }

    // ---------------------------------------------------------------- shaders
    /** Water height (metres) on the glass: wave trains + drifting noise + ripples (points or
     *  horizontal spans). Shared by the water pane and the tiles (wavy, refracting waterline).
     *  Needs uTime declared first. Ripple: uRip = x, y, start time, half-length; uRipP = strength, scale. */
    static final String NOISE_FN =
        "float h1(vec2 p){ uvec2 q = uvec2(ivec2(p) + 32768); uint h = q.x*1597334677u ^ q.y*3812015801u;\n" +
        "  h ^= h >> 16; h *= 2246822519u; h ^= h >> 13; h *= 3266489917u; h ^= h >> 16; return float(h) * (1./4294967296.); }\n" +
        "float vn(vec2 p){ vec2 i=floor(p), f=fract(p); vec2 u=f*f*f*(f*(f*6.-15.)+10.);\n" +
        "  return mix(mix(h1(i),h1(i+vec2(1,0)),u.x), mix(h1(i+vec2(0,1)),h1(i+vec2(1,1)),u.x), u.y); }\n" +
        "const mat2 RA = mat2(0.80,0.60,-0.60,0.80), RB = mat2(0.28,-0.96,0.96,0.28);\n";
    static final String WATER_FN = NOISE_FN +
        "uniform vec4 uRip[16]; uniform vec2 uRipP[16];\n" +
        "float wh(vec2 q){ float T = uTime;\n" +
        "  float h = 0.75*(0.0006*sin(dot(q, vec2(0.94,0.34))*90. - T*2.1)\n" +
        "          + 0.0005*sin(dot(q, vec2(-0.55,0.83))*130. - T*2.5)\n" +
        "          + 0.0003*sin(dot(q, vec2(0.20,-0.98))*210. - T*3.2)\n" +
        "          + 0.0010*(vn(q*35. + vec2(T*0.32, T*0.12)) - 0.5) + 0.0004*(vn(RA*q*80. - vec2(T*0.2, T*0.44)) - 0.5));\n" +
        "  for (int i = 0; i < 16; i++) {\n" +
        "    float sc = uRipP[i].y, a = T - uRip[i].z; if (a < 0. || a > 10.*sc) continue;\n" +
        "    vec2 d = q - uRip[i].xy; d.x = max(abs(d.x) - uRip[i].w, 0.);\n" +    // a span: distance to a segment
        "    float r = length(d), x = r - 0.10*a*sc, sg = (0.03 + 0.035*a)*sc;\n" +
        "    if (abs(x) > 3.*sg) continue;\n" +
        "    h += 0.0019 * uRipP[i].x * exp(-x*x/(sg*sg)) * exp(-a*0.45/sc) / (1. + r*5.) * sin(x*170./sc); }\n" +
        "  return h; }\n";
    /** The water height, computed ONCE per frame into a texture (window space, mm) by HM_FS; every
     *  other shader reads it with hm() instead of evaluating wh() (it used to run 4x per pixel per eye). */
    static final String HM_FN =
        "uniform highp sampler2D uHm; uniform vec2 uHmK;\n" +
        "float hm(vec2 q){ return textureLod(uHm, q*uHmK + 0.5, 0.).r*0.001; }\n";
    static final String HM_FS =
        "#version 300 es\nprecision highp float; precision highp int;\n" +
        "in vec2 vUV; out vec4 o; uniform float uTime; uniform vec2 uHmHalf;\n" +
        WATER_FN +
        "void main(){ o = vec4(wh((vUV*2. - 1.)*uHmHalf)*1000., 0., 0., 1.); }\n";

    static final String PT_VS =
        "#version 300 es\n" +
        "layout(location=0) in vec3 aPos; layout(location=1) in vec3 aCol;\n" +
        "uniform mat4 uVP, uModel; uniform vec3 uEye; uniform float uSize, uTime;\n" +
        "uniform vec4 uWake[96], uWakeD[96];\n" +   // fish trails: pos + time, heading + radius
        "uniform vec4 uLive[16], uLiveD[16]; uniform int uLiveN;\n" +   // fish in the galaxy now: pos + radius, heading
        "vec3 push(vec3 d, vec3 dir, float r){ dir /= length(dir); vec3 side = d - dir*dot(d, dir); vec3 sn = side/(length(side) + 1e-4);\n" +
        "  return (sn*1.0 + cross(dir, sn)*0.8 + dir*0.4) * r; }\n" +
        "out vec3 vC;\n" +
        // overlapping influences don't add up. Per fish (its bow wave + its trail): how far = its STRONGEST
        // influence, direction = the weighted average of its own sources (a new trail point is born identical
        // to the bow wave, so neither changes). Then the fish are combined the same way, max + average, so one
        // fish's new trail points can't tug the direction of stars another fish is pushing.
        "void main(){ vec3 w = (uModel*vec4(aPos,1.)).xyz;\n" +
        "  vec3 acc = vec3(0.); float stir = 0., mx = 0.;\n" +
        "  for (int k = 0; k < 16; k++) { if (k >= uLiveN) break;\n" +   // one fish: its bow wave + its trail
        "    float rg = uLiveD[k].w; int i0 = int(mod(rg, 128.) + 0.5), i1 = int(floor(rg/128. + 0.001));\n" +
        "    vec3 fa = vec3(0.); float fs = 0., fm = 0.;\n" +
        "    float lw = length(uLiveD[k].xyz);\n" +
        "    if (lw > 1e-3) { vec3 d = w - uLive[k].xyz; float r = uLive[k].w, f = exp(-dot(d,d)/(r*r)) * lw;\n" +
        "      if (f > 0.005) { fa += push(d, uLiveD[k].xyz, r) * f; fs += f; fm = f; } }\n" +
        "    for (int i = i0; i < i1; i++) {\n" +
        "    float a = uTime - uWake[i].w; if (a < 0. || a > 3.) continue;\n" +
        "    float r = uWakeD[i].w; vec3 d = w - uWake[i].xyz; float f = exp(-dot(d,d)/(r*r)); if (f < 0.005) continue;\n" +
        "    float env = exp(-a*1.2) * smoothstep(3., 2., a), fe = f*env*length(uWakeD[i].xyz);\n" +   // fully gone by 3 s
        "      fa += push(d, uWakeD[i].xyz, r) * fe; fs += fe; fm = max(fm, fe); }\n" +
        "    if (fs > 1e-4) { acc += fa / fs * fm; stir += fm; mx = max(mx, fm); } }\n" +
        "  vec3 disp = stir > 1e-4 ? acc / stir * mx : vec3(0.); w += disp; gl_Position = uVP*vec4(w, 1.);\n" +
        "  float d = max(distance(w, uEye), 0.05);\n" +
        "  gl_PointSize = clamp(uSize/d, 1.5, 64.); vC = aCol*(1. + min(length(disp)/0.03, 1.)); }\n";
    static final String PT_FS =
        "#version 300 es\nprecision mediump float; in vec3 vC; out vec4 o;\n" +
        "uniform vec3 uTint; uniform float uTintAmt, uGain;\n" +
        "void main(){ vec2 q = gl_PointCoord*2.-1.; float r = dot(q,q); if (r>1.) discard;\n" +
        "  vec3 c = mix(vC, uTint*(0.4+length(vC)*0.6), uTintAmt);\n" +
        "  float a = exp(-r*3.5); o = vec4(c*a*uGain, a); }\n";
    static final String QUAD_VS =
        "#version 300 es\nlayout(location=0) in vec2 aPos; out vec2 vUV;\n" +
        "void main(){ vUV = aPos*0.5+0.5; gl_Position = vec4(aPos,0.,1.); }\n";
    static final String OES_FS =
        "#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\n" +
        "precision mediump float; uniform samplerExternalOES uCam; uniform mat4 uTexM;\n" +
        "in vec2 vUV; out vec4 o;\n" +
        "void main(){ o = vec4(texture(uCam, (uTexM*vec4(vUV,0.,1.)).xy).rgb, 1.); }\n";
    static final String FROST_VS =
        "#version 300 es\nlayout(location=0) in vec2 aPos; uniform mat4 uVP; uniform vec2 uHalf;\n" +
        "out vec2 vWin; out vec2 vN;\n" +
        "void main(){ vWin = aPos*uHalf; vN = aPos; gl_Position = uVP*vec4(vWin,0.,1.); }\n";
    static final String FROST_FS =
        "#version 300 es\nprecision highp float; precision highp int;\n" +
        "in vec2 vWin; in vec2 vN; out vec4 o;\n" +
        "uniform sampler2D uBlur; uniform float uHasCam, uSceneDepth, uTime, uTint, uAmp, uGlow, uAqua, uFloorY;\n" +
        "uniform vec3 uTintMul, uTintAdd, uSeaMul, uSeaAdd, uGlowCol; uniform float uBright;\n" +
        "uniform vec3 uWinO, uWinR, uWinU, uWinN, uEye, uEyeW, uEyeAvg, uCamHead, uLensT; uniform mat3 uHeadInv, uLensR; uniform vec4 uIntr;\n" +
        "uniform float uRefr, uWaterBlur, uBevel; uniform vec2 uHalf, uSeaRot;\n" +
        NOISE_FN + HM_FN +
        "float hash(vec2 p){ return fract(sin(dot(p, vec2(12.9898,78.233)))*43758.5453); }\n" +
        "vec3 blurAt(vec2 uv, float lod, vec2 fc){\n" +
        "  float r = exp2(lod) * 0.9 / 1024.; float a0 = hash(fc)*6.2832; vec3 c = textureLod(uBlur, uv, lod).rgb;\n" +
        "  for (int i = 0; i < 8; i++) { float a = a0 + float(i)*2.39996; float rr = r*sqrt((float(i)+0.5)/8.);\n" +
        "    c += textureLod(uBlur, clamp(uv + vec2(cos(a),sin(a))*rr, 0.005, 0.995), lod).rgb; }\n" +
        "  return c/9.; }\n" +
        // ray from the eye through glass point P along dir -> camera texture uv (x < 0 if behind the camera)
        "vec2 proj(vec3 P, vec3 dir){ vec3 Q = uSceneDepth > 0. ? uEye + normalize(dir)*uSceneDepth : P;\n" +
        "  vec3 pc = uLensR*(uHeadInv*(Q - uCamHead) - uLensT); if (pc.z <= 0.05) return vec2(-1.);\n" +
        "  vec2 uv = vec2(uIntr.x*pc.x/pc.z + uIntr.z, uIntr.y*pc.y/pc.z + uIntr.w);\n" +
        "  return clamp(vec2(uv.x, 1.-uv.y), 0.01, 0.99); }\n" +
        // the sea behind the glass (not in passthrough): window-space ray -> light from above, sun shafts,
        // a sandy floor with caustics fading into the blue
        Aquarium.SEA_GRAD +
        "float caus(vec2 p){ float a = 1. - abs(vn(p + vec2(uTime*0.35, uTime*0.2))*2. - 1.);\n" +
        "  float b = 1. - abs(vn(RA*p*1.4 - vec2(uTime*0.25, uTime*0.31))*2. - 1.); return pow(a, 7.) + pow(b, 7.)*0.8; }\n" +
        "vec3 sea(vec3 d){ d = seaLevel(normalize(d));\n" +
        "  vec3 c = seaGrad(d);\n" +
        "  const vec3 S = vec3(0.2297, 0.9186, -0.3215);\n" +
        "  float sd = max(dot(d, S), 0.);\n" +
        "  c += vec3(0.55,0.85,0.85)*pow(sd, 20.)*0.45 + vec3(0.06,0.18,0.2)*pow(sd, 3.);\n" +
        "  vec3 ax = normalize(cross(S, vec3(0.,0.,1.))), ay = cross(S, ax);\n" +
        "  float an = atan(dot(d, ay), dot(d, ax)); vec2 cs = vec2(cos(an), sin(an));\n" +
        "  float r1 = vn(cs*7. + vec2(uTime*0.11, 3.1)), r2 = vn(cs*15. + vec2(-uTime*0.17, 9.7));\n" +
        "  c += vec3(0.20,0.45,0.48) * smoothstep(0.45, 1.0, r1*0.6 + r2*0.5) * smoothstep(0.0, 0.85, sd) * 0.6;\n" +
        "  if (d.y < -0.01) { vec3 e = seaLevel(uEyeW - uEyeAvg); float tt = (uFloorY - e.y)/d.y; vec2 fp = (e + d*tt).xz;\n" +
        "    float n = vn(fp*2.3)*0.6 + vn(fp*7.)*0.3 + vn(RB*fp*19.)*0.1;\n" +
        "    vec3 sand = mix(vec3(0.16,0.20,0.19), vec3(0.42,0.44,0.36), n) + caus(fp*3.)*vec3(0.22,0.42,0.42);\n" +
        "    c = mix(c, sand*vec3(0.55,0.85,0.9), exp(-tt*0.4)*smoothstep(-0.01, -0.06, d.y)); }\n" +
        "  return c; }\n" +
        "void main(){\n" +
        "  vec3 Pw = vec3(vWin, 0.), V0 = normalize(Pw - uEyeW);\n" +      // everything in window space
        "  const float w = 0.0015;\n" +
        "  vec2 sl = vec2(hm(vWin+vec2(w,0.)) - hm(vWin-vec2(w,0.)), hm(vWin+vec2(0.,w)) - hm(vWin-vec2(0.,w))) / (2.*w);\n" +
        "  vec3 dw = V0 + vec3(sl*uRefr, 0.), Nw = normalize(vec3(-sl*1.5, 1.));\n" +   // the water's slope bends the ray
        "  float shin = 220., sAmt = 0.30;\n" +
        // crystal bevel: a flat cut facet (hard ridge where it meets the water) and a rounded bullnose
        // whose slope starts at the facet's and rolls over toward the edge; mitred corners
        "  float bev = 0., line = 0.; vec3 bend = vec3(0.);\n" +
        "  vec2 ed = uHalf - abs(vWin); float dm = min(ed.x, ed.y);\n" +
        "  if (uBevel > 0. && dm < uBevel) {\n" +
        "    bev = 1.;\n" +
        "    float ro = uBevel*0.45, u = clamp((ro - dm)/ro, 0., 1.);\n" +
        "    float s = dm < ro ? tan(mix(0.398, 1.25, u)) : 0.42;\n" +
        "    vec2 dir = ed.x < ed.y ? vec2(sign(vWin.x), 0.) : vec2(0., sign(vWin.y));\n" +
        "    bend = -vec3(dir, 0.) * min(s, 1.0) * 0.17;\n" +              // refraction capped: stays in the camera view
        "    dw = V0 + bend; Nw = normalize(vec3(dir*s, 1.));\n" +
        "    shin = 400.; sAmt = 0.6;\n" +
        "    float lw = 0.0006;\n" +
        "    line = max(1. - smoothstep(0., lw, abs(dm - uBevel)),\n" +
        "               (1. - smoothstep(0., lw, abs(ed.x - ed.y))) * (dm < ro ? 0.4 : 1.));\n" +
        "    line += u*u*0.15;\n" +
        "  }\n" +
        "  vec3 L = normalize(vec3(-0.35, 0.65, 0.7));\n" +
        "  float spec = pow(max(dot(Nw, normalize(L - V0)), 0.), shin) * sAmt;\n" +
        "  vec3 col = vec3(0.10,0.11,0.16);\n" +
        "  if (uHasCam > 0.5 && uAqua < 0.999) {\n" +                       // the room through the water
        "    mat3 W2 = mat3(uWinR, uWinU, uWinN); vec3 P = uWinO + W2*Pw, d = W2*dw;\n" +
        "    vec2 tuv = proj(P, d);\n" +
        "    if (bev > 0.5) {\n" +                                          // prism: R/G/B bend slightly differently
        "      vec3 bw = W2*bend, d0 = d - bw;\n" +
        "      vec2 ur = proj(P, d0 + bw*0.93), ub = proj(P, d0 + bw*1.07);\n" +
        "      if (tuv.x >= 0. && ur.x >= 0. && ub.x >= 0.)\n" +
        "        col = vec3(textureLod(uBlur, ur, uWaterBlur).r, textureLod(uBlur, tuv, uWaterBlur).g, textureLod(uBlur, ub, uWaterBlur).b);\n" +
        "      col = col*1.06 + vec3(0.015, 0.02, 0.03) + line*0.28;\n" +
        "    } else if (tuv.x >= 0.) col = blurAt(tuv, uWaterBlur, gl_FragCoord.xy);\n" +
        // "amplified" passthrough (soft exposure curve) + soft Caribbean-blue tint
        "    col = mix(col, (1. - exp(-col*1.6)) / (1. - exp(-1.6)), uAmp);\n" +
        "    col = mix(col, uTintMul*col + uTintAdd, uTint);\n" +   // background tint (gear menu; default = Caribbean blue)
        "  }\n" +
        "  if (uAqua > 0.001) {\n" +                                        // the sea
        "    vec3 a = bev > 0.5 ? vec3(sea(dw - bend*0.07).r, sea(dw).g, sea(dw + bend*0.07).b)*1.06 + line*0.22 : sea(dw);\n" +
        "    a = a*uSeaMul + uSeaAdd;\n" +                            // the same tint, relative to the default (sea unchanged at default)
        "    col = mix(col, a, uAqua); }\n" +
        "  col = mix(col, mix(col, vec3(0.82,0.87,0.95), 0.04) * 0.9, 1. - uAqua);\n" +   // light milky haze on the room
        "  col *= uBright;\n" +                                                            // background brightness
        "  col += (hash(gl_FragCoord.xy + floor(uTime*24.)) - 0.5) * 0.015;\n" +           // fine grain
        "  col += spec;\n" +
        // bevel glow: soft light inside the crystal band, a bright inner edge, a halo bleeding onto
        // the water, with a slow shimmer travelling around the frame
        "  { vec2 eg = uHalf - abs(vWin); float dg = min(eg.x, eg.y);\n" +
        "    float band = step(dg, uBevel), edge = exp(-abs(dg - uBevel)/0.0022), halo = step(uBevel, dg)*exp(-(dg - uBevel)/0.011);\n" +
        "    float sh = 0.8 + 0.2*sin(uTime*1.4 - (vWin.x*1.3 + vWin.y)*9.);\n" +
        "    col += uGlow * uGlowCol * (band*0.16 + edge*0.42 + halo*0.2 + band*smoothstep(uBevel*0.6, 0., dg)*0.18) * sh; }\n" +
        "  o = vec4(col, 1.); }\n";

    /** Water on a tile that just came out of the pool (uv space: y runs DOWN the face). T = seconds since it
     *  surfaced. A film drains off downward with a wavy edge, leaving beads that wobble, then slide off
     *  (accelerating, stretched into teardrops, with a short wet trail). Each bead is a tiny lens: it shows
     *  the art behind it flipped. Out: uv offset, glint, wetness, bead edge. */
    static final String WET_FN =
        "float hs1(float n){ return fract(sin(n*127.1)*43758.5453); }\n" +
        "void wetFx(vec2 uv, float T, out vec2 off, out float hl, out float wet, out float rim, out float blur){\n" +
        "  off = vec2(0.); hl = 0.; wet = 0.; rim = 0.; blur = 0.;\n" +
        "  vec2 p = vec2(uv.x*uAspect, uv.y);\n" +
        "  float edge = T*2.4 - 0.12 + 0.035*sin(p.x*23. + 1.7) + 0.02*sin(p.x*51. + 0.4);\n" +     // film's top edge sinks
        "  float film = smoothstep(edge - 0.025, edge + 0.025, p.y) * smoothstep(0.75, 0.45, T);\n" +
        "  wet = film*0.75; off += film*0.004*vec2(sin(p.y*40. - T*20.), cos(p.x*37. + T*15.));\n" +
        "  hl += film*smoothstep(0.03, 0., abs(p.y - edge))*0.35;\n" +                                  // bright meniscus line
        "  const float CW = 0.11; float c = floor(p.x/CW);\n" +
        "  float alive = smoothstep(3.4, 2.4, T);\n" +
        "  for (int k = 0; k < 4; k++) {\n" +
        "    float s = c*7.31 + float(k)*1.93 + 3.;\n" +
        "    float h1 = hs1(s), h2 = hs1(s + 0.37), h3 = hs1(s + 0.71), h4 = hs1(s + 0.93);\n" +
        "    float r = 0.014 + h2*0.02;\n" +
        "    float x = (c + 0.5 + (h1 - 0.5)*0.24)*CW;\n" +
        "    float mA = 0.004 + 0.008*h2, mf = 8. + 6.*h4, mp = s*3.;\n" +          // runs meander a little
        "    float xp = x + mA*sin(p.y*mf + mp);\n" +                               // the run's centre at this row
        "    float y0 = 0.05 + h3*0.85, td = 0.3 + h4*0.55, a = 2.5 + h1*5.5;\n" +
        "    if (p.y < y0 - 0.06) continue;\n" +                                    // above where it started: nothing
        "    float tt = max(T - td, 0.);\n" +
        "    float y = y0 + 0.5*a*tt*tt + 0.003*sin(T*31. + s)*(1. - step(td, T));\n" +   // wobbles, then slides
        "    float st = 1. + min(a*tt*0.35, 1.2);\n" +                             // the faster, the longer
        "    vec2 d = vec2(p.x - (x + mA*sin(y*mf + mp)), p.y - y); d.y /= d.y < 0. ? st*1.5 : 1.;\n" +  // round head, tail stretched up
        "    float q = length(d)/r;\n" +
        "    if (q < 1.) { float z = sqrt(1. - q*q);\n" +
        "      off -= d*1.7*alive;\n" +                                             // lens: flipped image of the art
        "      hl += (smoothstep(0.26, 0.0, length(d/r - vec2(-0.35, -0.4)))*0.5 + smoothstep(0.7, 1.0, q)*0.2)*alive;\n" +
        "      rim = max(rim, smoothstep(0.55, 1.0, q)*(1. - smoothstep(0.92, 1.0, q)*0.5)*alive); wet = max(wet, alive); }\n" +
        // its rivulet (like water running down a camera lens): a soft streak that smears what's behind it
        // vertically, bends it sideways like a long lens, bright along both edges; thins and fades after it passes
        "    else if (p.y > y0 && p.y < y) {\n" +
        "      float age = tt - sqrt(2.*(p.y - y0)/a);\n" +
        "      float wR = r*0.85*(0.5 + 0.5*exp(-age*0.9)), dx = p.x - xp;\n" +
        "      if (abs(dx) < wR) { float u = abs(dx)/wR;\n" +
        "        float rv = exp(-age*1.6)*smoothstep(0., 0.05, age + 0.05)*alive*(1. - u*u)*(0.35 + 0.65*h2);\n" +
        "        off.x -= dx*0.9*rv;\n" +
        "        blur = max(blur, rv); wet = max(wet, rv*0.7);\n" +
        "        hl += smoothstep(0.6, 0.95, u)*rv*0.2 + smoothstep(0.35, 0., u)*rv*0.05; } }\n" +
        "  } }\n";

    static final String TILE_VS =
        "#version 300 es\n" +
        "layout(location=0) in vec3 aPos; layout(location=1) in vec3 aNrm; layout(location=2) in vec2 aUV;\n" +
        "uniform mat4 uMVP, uModel;\n" +
        "out vec3 vW; out vec3 vN; out vec2 vUV; out float vFront;\n" +
        "void main(){ vec4 w = uModel*vec4(aPos,1.); vW = w.xyz; vN = mat3(uModel)*aNrm; vUV = aUV;\n" +
        "  vFront = aNrm.z; gl_Position = uMVP*vec4(aPos,1.); }\n";
    static final String TILE_FS =
        "#version 300 es\nprecision highp float;\n" +
        "in vec3 vW; in vec3 vN; in vec2 vUV; in float vFront; out vec4 o;\n" +
        "uniform sampler2D uAtlas, uCam; uniform vec4 uCell; uniform vec3 uEye, uColor;\n" +
        "uniform float uTime, uHover, uHasCam, uAlpha, uRefl, uChrome, uWet, uAspect;\n" +
        "uniform vec4 uBtn; uniform float uBtnAmt;\n" +   // tile back: the pointed-at button glows (rect in face uv)
        NOISE_FN + HM_FN + WET_FN +
        // shiny trophy environment (N64 Mario Kart chrome): bright sky + puffy clouds, glowing pink-gold
        // horizon, warm checkered ground, a sun glint. R = reflection direction in window space.
        "vec3 envMap(vec3 R){ R = normalize(R); float y = R.y;\n" +
        "  vec2 az = normalize(R.xz + 1e-4);\n" +
        "  vec3 sky = mix(vec3(0.20,0.45,1.0), vec3(0.62,0.88,1.0), smoothstep(0.75, 0.05, y));\n" +
        "  float cl = vn(az*2.6 + vec2(y*5., uTime*0.03)) * 0.65 + vn(az*6.1 - vec2(y*9., 0.)) * 0.35;\n" +
        "  sky = mix(sky, vec3(1.0, 0.98, 1.0), smoothstep(0.52, 0.72, cl) * smoothstep(0.02, 0.25, y) * smoothstep(0.9, 0.5, y));\n" +
        "  vec2 g = R.xz / min(y, -0.05);\n" +                                       // ground plane, checkered
        "  float ch = mod(floor(g.x*1.6) + floor(g.y*1.6), 2.);\n" +
        "  vec3 ground = mix(vec3(1.0, 0.62, 0.18), vec3(0.95, 0.35, 0.55), ch) * mix(1.0, 0.55, smoothstep(-0.1, -0.9, y));\n" +
        "  vec3 c = y > 0. ? sky : ground;\n" +
        "  c = mix(c, vec3(1.0, 0.85, 0.95), exp(-abs(y)*16.));\n" +                 // glowing horizon band
        "  c += vec3(1.0, 0.95, 0.8) * (pow(max(dot(R, normalize(vec3(-0.45, 0.7, 0.55))), 0.), 180.)*3.\n" +
        "     + pow(max(dot(R, normalize(vec3(-0.45, 0.7, 0.55))), 0.), 12.)*0.35);\n" +   // sun glint + glow
        "  return c; }\n" +
        "void main(){\n" +
        "  vec3 n = normalize(vN); vec3 V = normalize(uEye - vW);\n" +
        "  if (uRefl > 0.5 && (vW.z > 0. || vW.z < -0.035)) discard;\n" +   // reflection: above the water, or faded out                 // mirror image of a submerged part
        "  float surf = 0.; vec2 sl = vec2(0.);\n" +
        "  if (vW.z < 0.015) {\n" +                                      // near/below the surface: real water height
        "    const float e = 0.0015; float h0 = hm(vW.xy);\n" +
        "    sl = vec2(hm(vW.xy + vec2(e,0.)) - h0, hm(vW.xy + vec2(0.,e)) - h0) / e;\n" +
        "    surf = h0 * 3.5; }\n" +                                     // exaggerated so the waterline visibly waves
        "  float depth = surf - vW.z;\n" +                              // below the water surface
        "  float sub = clamp(depth/0.035, 0., 1.);\n" +
        "  vec2 uv = vUV;\n" +
        "  if (depth > 0. || uRefl > 0.5) uv += sl * (uRefl > 0.5 ? 0.35 : 0.12) * smoothstep(0., 0.004, max(depth, uRefl))\n" +
        "                       + vec2(sin(vW.y*190. + uTime*2.7), cos(vW.x*170. + uTime*2.3)) * 0.006 * sub;\n" +
        "  bool front = vFront > 0.99;\n" +
        "  vec2 wOff = vec2(0.); float wHl = 0., wWet = 0., wRim = 0.;\n" +
        "  float above = 1. - smoothstep(-0.0005, 0.0015, depth);\n" +   // beads end AT the (wavy) waterline, ~2 mm soft
        "  float wBlur = 0.;\n" +
        "  if (uWet < 3.5 && uRefl < 0.5 && above > 0.) {\n" +          // just came out of the water: still wet
        "    wetFx(vUV, uWet, wOff, wHl, wWet, wRim, wBlur); float dry = above;\n" +
        "    if (!front) { wOff = vec2(0.); wHl *= 0.5; wRim = 0.; wBlur = 0.; }\n" +  // the bevel just gets the film's sheen
        "    wOff *= dry; wHl *= dry; wWet *= dry; wRim *= dry; wBlur *= dry; uv += wOff; }\n" +
        "  vec3 face = texture(uAtlas, uCell.xy + clamp(uv, 0.002, 0.998)*uCell.zw).rgb;\n" +
        "  if (wBlur > 0.01) {\n" +                                     // rivulet: smear the art down the run
        "    vec3 sm = face*0.34;\n" +
        "    for (int k = 1; k <= 2; k++) { vec2 dv = vec2(0., 0.022*float(k));\n" +
        "      sm += 0.165*(texture(uAtlas, uCell.xy + clamp(uv + dv, 0.002, 0.998)*uCell.zw).rgb + texture(uAtlas, uCell.xy + clamp(uv - dv, 0.002, 0.998)*uCell.zw).rgb); }\n" +
        "    face = mix(face, sm*0.92 + 0.06, wBlur); }\n" +
        "  vec3 L = normalize(vec3(-0.35, 0.65, 0.7));\n" +
        "  float diff = max(dot(n, L), 0.);\n" +
        "  float spec = pow(max(dot(n, normalize(L+V)), 0.), front ? 70. : 160.);\n" +
        "  float fres = pow(1. - max(dot(n, V), 0.), 3.);\n" +
        "  vec3 c = front ? face*(0.86 + 0.2*diff) : uColor*(0.25 + 0.55*diff) + vec3(0.06,0.08,0.1);\n" +
        // chrome: the sides + bevel are mirror metal tinted by the tile's colour; the art gets a fresnel sheen
        "  vec3 env = envMap(reflect(-V, n));\n" +
        "  vec3 tint = mix(uColor, vec3(1.), 0.45);\n" +
        "  if (!front) c = mix(c, env*tint*1.05, 0.85*uChrome);\n" +
        "  else c += env*tint*(0.06 + 0.5*fres)*uChrome;\n" +
        // crystal edges: the bevel + sides catch the light and a smear of the room (camera matcap)
        "  if (!front && uHasCam > 0.5) c += (1. - 0.7*uChrome) * texture(uCam, clamp(0.5 + n.xy*0.42, 0.02, 0.98)).rgb * 0.35;\n" +
        "  c += spec*(front ? 0.18 : 0.7) + fres*mix(uColor, vec3(1.), 0.5)*0.35;\n" +
        "  c += uHover * (0.07 + fres*0.6) * mix(uColor, vec3(1.), 0.35);\n" +
        "  if (uBtnAmt > 0.001 && front) { vec2 as = vec2(uAspect, 1.), hb = (uBtn.zw - uBtn.xy)*0.5*as;\n" +
        "    vec2 q = abs((vUV - (uBtn.xy + uBtn.zw)*0.5)*as) - hb + hb.y;\n" +
        "    float sd = length(max(q, 0.)) - hb.y;\n" +
        "    c += uBtnAmt * vec3(1., 0.85, 0.5) * (0.22*smoothstep(0.004, -0.004, sd) + 0.35*exp(-abs(sd)*60.)); }\n" +
        // wet: a touch darker + glossier, beads with a dark edge and a bright glint
        "  if (wWet + wHl > 0.) { c *= 1. - 0.14*wWet - 0.22*wRim; c += wWet*(spec*0.6 + fres*0.25 + 0.035) + wHl*vec3(0.95, 1.0, 1.0); }\n" +
        // underwater: bluer, darker, caustic shimmer, then gone
        // classic iterated caustic network (organic, no grid)
        "  if (sub > 0.001 && uRefl < 0.5) {\n" +
        "  vec2 cp = mod(vW.xy*95., 6.2832) - 250.; vec2 ci = cp; float cc = 1.;\n" +
        "  for (int k = 0; k < 4; k++) { float tt = uTime*0.45*(1. - 3.5/float(k+1));\n" +
        "    ci = cp + vec2(cos(tt - ci.x) + sin(tt + ci.y), sin(tt - ci.y) + cos(tt + ci.x));\n" +
        "    cc += 1./length(vec2(cp.x/(sin(ci.x + tt)/0.005), cp.y/(cos(ci.y + tt)/0.005))); }\n" +
        "  cc = 1.17 - pow(cc/4., 1.4); float caus = clamp(pow(abs(cc), 8.), 0., 1.5);\n" +
        "  c = mix(c, c*vec3(0.45,0.78,0.9) + vec3(0.02,0.07,0.09) + caus*vec3(0.25,0.4,0.45), sub);\n" +
        "  } else if (sub > 0.001) c = mix(c, c*vec3(0.45,0.78,0.9) + vec3(0.02,0.07,0.09), sub);\n" +
        "  float a = (1. - smoothstep(0.015, 0.085, depth)) * uAlpha;\n" +
        "  if (uRefl > 0.5) {\n" +                                       // reflection in the water: dim, blue, rippled
        "    float rd = -vW.z;\n" +
        "    c = c*vec3(0.45,0.65,0.78) + vec3(0.02,0.05,0.07);\n" +
        "    a = 0.26 * (1. - smoothstep(0.0, 0.035, rd)) * uAlpha;\n" +
        "    o = vec4(c*a, a); return; }\n" +
        "  c += exp(-abs(depth)*1100.)*0.5 * (1. + 2.5*length(sl));\n" + // meniscus, brighter where the water slopes
        "  o = vec4(c*a, a); }\n";

    static final String PART_VS =
        "#version 300 es\n" +
        "layout(location=0) in vec3 aPos; layout(location=1) in vec3 aInfo;\n" +   // type, life 0..1, size
        "uniform mat4 uVP; uniform vec3 uEye; uniform float uSize;\n" +
        "out vec3 vInfo;\n" +
        "void main(){ gl_Position = uVP*vec4(aPos,1.); vInfo = aInfo;\n" +
        "  gl_PointSize = clamp(uSize*aInfo.z/max(distance(aPos, uEye), 0.05), 1.5, 48.); }\n";
    static final String PART_FS =
        "#version 300 es\nprecision mediump float; in vec3 vInfo; out vec4 o;\n" +
        "void main(){ vec2 q = gl_PointCoord*2.-1.; float r = length(q); if (r > 1.) discard;\n" +
        "  float fade = smoothstep(0., 0.15, vInfo.y);\n" +
        "  float hl = smoothstep(0.35, 0., length(q - vec2(-0.35, -0.35)));\n" +
        "  if (vInfo.x < 0.5 || vInfo.x > 1.5) {\n" +                     // bubble: thin bright rim + glint
        "    float rim = smoothstep(0.62, 0.86, r) * smoothstep(1.0, 0.9, r);\n" +
        "    float a = (rim*0.7 + hl*0.8 + 0.06) * fade;\n" +
        "    o = vec4(vec3(0.75, 0.95, 1.0)*a, a*0.9);\n" +
        "  } else {\n" +                                                  // drop: clear bead, bright edge + glint
        "    float a = (0.25 + 0.5*smoothstep(0.5, 1.0, r) + hl) * smoothstep(1.0, 0.85, r) * fade;\n" +
        "    o = vec4(vec3(0.85, 0.95, 1.0)*a, a*0.8); } }\n";

    static int shader(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) Log.e(TAG, "shader: " + GLES30.glGetShaderInfoLog(s));
        return s;
    }

    static int program(String vs, String fs) {
        int p = GLES30.glCreateProgram();
        GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, vs));
        GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, fs));
        GLES30.glLinkProgram(p);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) Log.e(TAG, "link: " + GLES30.glGetProgramInfoLog(p));
        return p;
    }

    // ---------------------------------------------------------------- meshes
    static class Mesh {
        int vao, count, ebo = 0;
        /** Indexed copy of a triangle list: identical vertices shared, so the GPU's vertex cache runs the
         *  vertex shader ~once per vertex instead of once per triangle corner (the fish's refraction is per vertex). */
        static Mesh indexed(float[] data, int fpv) {
            java.util.HashMap<java.util.List<Float>, Integer> seen = new java.util.HashMap<>();
            int n = data.length / fpv;
            float[] uniq = new float[data.length];
            short[] idx = new short[n];
            int u = 0;
            for (int i = 0; i < n; i++) {
                Float[] key = new Float[fpv];
                for (int k = 0; k < fpv; k++) key[k] = data[i * fpv + k];
                java.util.List<Float> kl = java.util.Arrays.asList(key);
                Integer at = seen.get(kl);
                if (at == null) { at = u++; seen.put(kl, at); System.arraycopy(data, i * fpv, uniq, at * fpv, fpv); }
                idx[i] = (short) (int) at;
            }
            Mesh m = new Mesh(java.util.Arrays.copyOf(uniq, u * fpv), fpv);
            int[] id = new int[1];
            GLES30.glGenBuffers(1, id, 0);
            m.ebo = id[0];
            GLES30.glBindVertexArray(m.vao);
            java.nio.ShortBuffer sb = ByteBuffer.allocateDirect(n * 2).order(ByteOrder.nativeOrder()).asShortBuffer();
            sb.put(idx).position(0);
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, m.ebo);
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, n * 2, sb, GLES30.GL_STATIC_DRAW);
            GLES30.glBindVertexArray(0);
            m.count = n;
            Log.i(TAG, "indexed mesh: " + n + " corners -> " + u + " vertices");
            return m;
        }
        Mesh(float[] data, int fpv) {
            count = data.length / fpv;
            FloatBuffer fb = ByteBuffer.allocateDirect(data.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            fb.put(data).position(0);
            int[] id = new int[2];
            GLES30.glGenVertexArrays(1, id, 0);
            GLES30.glGenBuffers(1, id, 1);
            vao = id[0];
            GLES30.glBindVertexArray(vao);
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, id[1]);
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.length * 4, fb, GLES30.GL_STATIC_DRAW);
            if (fpv == 2) {
                GLES30.glEnableVertexAttribArray(0);
                GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0);
            } else {
                GLES30.glEnableVertexAttribArray(0);
                GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, fpv * 4, 0);
                GLES30.glEnableVertexAttribArray(1);
                GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, fpv * 4, 12);
                if (fpv == 8) {
                    GLES30.glEnableVertexAttribArray(2);
                    GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, 32, 24);
                }
            }
            GLES30.glBindVertexArray(0);
        }
        void draw() {
            GLES30.glBindVertexArray(vao);
            if (ebo != 0) GLES30.glDrawElements(GLES30.GL_TRIANGLES, count, GLES30.GL_UNSIGNED_SHORT, 0);
            else GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, count);
        }
    }

    /**
     * Unit tile (-0.5..0.5, front face at z = 0, extruded back to -d): rounded corners (radius r),
     * a 45 degree crystal chamfer of width b around the face, straight sides. pos, normal, uv.
     * Sides first and the face last, so blending draws the face over its own edges.
     */
    static float meshW = 1;   // width of the mesh being built (uv.x spans it)

    static float[] tileMesh(float wd, float r, float b, float d, int seg) {
        meshW = wd;
        ArrayList<float[]> fr = new ArrayList<>(), ou = new ArrayList<>();   // {x, y, nx, ny}
        float c = 0.5f - r, cxx = wd / 2 - r;
        float[][] cc = {{cxx, -c}, {cxx, c}, {-cxx, c}, {-cxx, -c}};
        for (int k = 0; k < 4; k++) for (int s = 0; s <= seg; s++) {
            double a = Math.PI / 2 * (k - 1) + Math.PI / 2 * s / seg;
            float nx = (float) Math.cos(a), ny = (float) Math.sin(a);
            fr.add(new float[]{cc[k][0] + (r - b) * nx, cc[k][1] + (r - b) * ny, nx, ny});
            ou.add(new float[]{cc[k][0] + r * nx, cc[k][1] + r * ny, nx, ny});
        }
        ArrayList<Float> o = new ArrayList<>();
        int n = fr.size();
        float k = (float) Math.sqrt(0.5);
        for (int i = 0; i < n; i++) {   // sides
            float[] a = ou.get(i), bb = ou.get((i + 1) % n);
            float[][] q = {{a[0], a[1], -b, a[2], a[3], 0}, {bb[0], bb[1], -b, bb[2], bb[3], 0},
                           {bb[0], bb[1], -d, bb[2], bb[3], 0}, {a[0], a[1], -d, a[2], a[3], 0}};
            quad(o, q);
        }
        for (int i = 0; i < n; i++) {   // chamfer
            float[] a = fr.get(i), bb = fr.get((i + 1) % n), A = ou.get(i), B = ou.get((i + 1) % n);
            float[][] q = {{a[0], a[1], 0, a[2] * k, a[3] * k, k}, {bb[0], bb[1], 0, bb[2] * k, bb[3] * k, k},
                           {B[0], B[1], -b, B[2] * k, B[3] * k, k}, {A[0], A[1], -b, A[2] * k, A[3] * k, k}};
            quad(o, q);
        }
        for (int i = 0; i < n; i++) {   // face (fan)
            float[] a = fr.get(i), bb = fr.get((i + 1) % n);
            vert(o, 0, 0, 0, 0, 0, 1); vert(o, a[0], a[1], 0, 0, 0, 1); vert(o, bb[0], bb[1], 0, 0, 0, 1);
        }
        float[] out = new float[o.size()];
        for (int i = 0; i < out.length; i++) out[i] = o.get(i);
        return out;
    }

    static void vert(ArrayList<Float> o, float x, float y, float z, float nx, float ny, float nz) {
        o.add(x); o.add(y); o.add(z); o.add(nx); o.add(ny); o.add(nz); o.add(x / meshW + 0.5f); o.add(0.5f - y);
    }

    static void quad(ArrayList<Float> o, float[][] q) {
        for (int i : new int[]{0, 1, 2, 0, 2, 3}) vert(o, q[i][0], q[i][1], q[i][2], q[i][3], q[i][4], q[i][5]);
    }

    /** Globular cluster: dense hot core, swirling arms, a faint halo. pos+colour per point. */
    static float[] clusterMesh(int n) {
        java.util.Random rnd = new java.util.Random(7);
        float[] o = new float[n * 6];
        for (int i = 0; i < n; i++) {
            float x, y, z;
            int kind = i % 10;
            if (kind < 5) {                      // core: gaussian ball
                x = (float) rnd.nextGaussian() * .18f; y = (float) rnd.nextGaussian() * .18f; z = (float) rnd.nextGaussian() * .18f;
            } else if (kind < 9) {               // two spiral arms in a tilted disc
                float r = (float) Math.pow(rnd.nextFloat(), 0.7) * .95f + .1f;
                float a = (kind % 2) * (float) Math.PI + r * 5.5f + (float) rnd.nextGaussian() * .25f;
                x = (float) Math.cos(a) * r; z = (float) Math.sin(a) * r;
                y = (float) rnd.nextGaussian() * .04f * (1.2f - r);
            } else {                             // halo
                double u = rnd.nextDouble() * 2 - 1, th = rnd.nextDouble() * Math.PI * 2;
                float r = .4f + rnd.nextFloat() * .9f, sq = (float) Math.sqrt(1 - u * u);
                x = r * sq * (float) Math.cos(th); y = r * (float) u; z = r * sq * (float) Math.sin(th);
            }
            float d = (float) Math.sqrt(x * x + y * y + z * z);
            float h = Math.min(1f, d / 1.0f);
            // hot white-pink core -> magenta -> cyan-blue edge
            float cr = 1.0f - .55f * h, cg = .85f - .6f * h + .35f * h * h, cb = .9f + .1f * h;
            float b = .55f + .45f * rnd.nextFloat();
            o[i * 6] = x; o[i * 6 + 1] = y; o[i * 6 + 2] = z;
            o[i * 6 + 3] = cr * b; o[i * 6 + 4] = cg * b; o[i * 6 + 5] = cb * b;
        }
        return o;
    }


    // ---------------------------------------------------------------- head pose
    static float[] qrot(float[] q, int o, float x, float y, float z) {
        float qx = q[o], qy = q[o + 1], qz = q[o + 2], qw = q[o + 3];
        float tx = 2 * (qy * z - qz * y), ty = 2 * (qz * x - qx * z), tz = 2 * (qx * y - qy * x);
        return new float[]{x + qw * tx + (qy * tz - qz * ty), y + qw * ty + (qz * tx - qx * tz), z + qw * tz + (qx * ty - qy * tx)};
    }

    static float[] qmat(float[] q, int o) {
        float x = q[o], y = q[o + 1], z = q[o + 2], w = q[o + 3];
        return new float[]{1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
                           2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
                           2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)};
    }

    /** Eye positions in window coordinates, locked to the real panel (stationary space), or null. */
    float[][] trackedEyes() {
        int f = HeadTracker.get(pose);
        if ((f & 192) == 192) {   // Meta's window poses live in the STATIONARY space
            System.arraycopy(pose, 21, pose, 7, 7);
            f = (f & ~12) | 12;
        }
        lastFlags = f;
        if (!(haveReal && (f & 12) == 12)) { headInfo = "head: no pose (flags " + f + ", window " + haveReal + ")"; return null; }
        float[] q = {realWin[3], realWin[4], realWin[5], realWin[6]};
        float[] R = qrot(q, 0, 1, 0, 0), U = qrot(q, 0, 0, 1, 0), N = qrot(q, 0, 0, 0, 1);
        float[] rt = qrot(pose, 7, 1, 0, 0);
        float[][] eyes = new float[2][];
        for (int e = 0; e < 2; e++) {
            float s = (e == 0 ? -1 : 1) * ipd / 2;
            float px = pose[11] + rt[0] * s - realWin[0], py = pose[12] + rt[1] * s - realWin[1],
                  pz = pose[13] + rt[2] * s - realWin[2];
            eyes[e] = new float[]{px * R[0] + py * R[1] + pz * R[2], px * U[0] + py * U[1] + pz * U[2],
                                  Math.max(0.05f, px * N[0] + py * N[1] + pz * N[2])};
        }
        float[] ut = qrot(pose, 7, 0, 1, 0);   // the head's up axis in window space (for sound elevation)
        headU[0] = ut[0] * R[0] + ut[1] * R[1] + ut[2] * R[2];
        headU[1] = ut[0] * U[0] + ut[1] * U[1] + ut[2] * U[2];
        headU[2] = ut[0] * N[0] + ut[1] * N[1] + ut[2] * N[2];
        widthM = realW;
        headInfo = String.format("panel %.2fx%.2f m, head (%.2f, %.2f, %.2f)", realW, realH,
                (eyes[0][0] + eyes[1][0]) / 2, (eyes[0][1] + eyes[1][1]) / 2, (eyes[0][2] + eyes[1][2]) / 2);
        return eyes;
    }

    // ---------------------------------------------------------------- lifecycle
    @Override
    public void onSurfaceCreated(GL10 unused, EGLConfig cfg) {
        gpu.init();
        ULOC.clear();
        ptProg = program(PT_VS, PT_FS);
        hmProg = program(QUAD_VS, HM_FS);
        { int[] hb = new int[1]; GLES30.glGenFramebuffers(1, hb, 0); hmFbo = hb[0]; GLES30.glGenTextures(1, hb, 0); hmTex = hb[0]; hmW = hmH = 0; }
        { int[] mv = new int[1]; GLES30.glGetIntegerv(GLES30.GL_MAX_VERTEX_UNIFORM_VECTORS, mv, 0); Log.i(TAG, "GL max vertex uniform vectors " + mv[0]); }
        oesProg = program(QUAD_VS, OES_FS);
        frostProg = program(FROST_VS, FROST_FS);
        tileProg = program(TILE_VS, TILE_FS);
        partProg = program(PART_VS, PART_FS);
        int[] pb = new int[2];
        GLES30.glGenVertexArrays(1, pb, 0); GLES30.glGenBuffers(1, pb, 1);
        partVao = pb[0]; partVbo = pb[1];
        GLES30.glBindVertexArray(partVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, partVbo);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, MAXP * 24, null, GLES30.GL_STREAM_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 24, 0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 24, 12);
        GLES30.glBindVertexArray(0);
        int[] id = new int[1];
        GLES30.glGenTextures(1, id, 0);
        oesTex = id[0];
        GLES30.glBindTexture(0x8D65, oesTex);
        GLES30.glTexParameteri(0x8D65, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(0x8D65, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        int[] cf = new int[1], ct = new int[1];
        GLES30.glGenFramebuffers(1, cf, 0); GLES30.glGenTextures(1, ct, 0);
        clearFbo = cf[0]; clearTex = ct[0];
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, clearTex);
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, CLEAR_RES, CLEAR_RES, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D);
        texParams(GLES30.GL_LINEAR_MIPMAP_LINEAR);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, clearFbo);
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, clearTex, 0);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        if (cam != null) cam.stop();
        cam = new CamFeed(oesTex);
        camValid = false;
        if (act != null && act.resumed) act.runOnUiThread(act::applyBg);   // starts the camera unless it's the sea
        aquarium.pool = this;
        aquarium.init();
        particles = new Mesh(clusterMesh(6000), 6);
        quad = new Mesh(new float[]{-1, -1, 1, -1, 1, 1, -1, -1, 1, 1, -1, 1}, 2);
        tile = new Mesh(tileMesh(1, 0.14f, 0.04f, 0.11f, 6), 8);
        tileWide = new Mesh(tileMesh(Apps.WIDE_ASPECT, 0.14f, 0.04f, 0.11f, 6), 8);
        // the back of a flipped tile: the same face + chamfer, no sides, stuck on the tile's rear
        back = new Mesh(tileMesh(1, 0.14f, 0.04f, 0.04f, 6), 8);
        backWide = new Mesh(tileMesh(Apps.WIDE_ASPECT, 0.14f, 0.04f, 0.04f, 6), 8);
        card = -1; cardTex = 0;
        atlas = new int[0];
        if (apps != null && pending == null) pending = apps;   // context lost: upload the atlas again
        apps = null;
        riseT0 = t;
    }

    static void texParams(int minFilter) {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, minFilter);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
    }

    @Override
    public void onSurfaceChanged(GL10 unused, int width, int height) { w = width; h = height; }

    void takeApps() {
        Apps a = pending;
        if (a == null || (card >= 0 && apps != null)) return;   // a tile is turned over: the new list waits until it is back
        pending = null;
        if (atlas.length > 0) GLES30.glDeleteTextures(atlas.length, atlas, 0);
        atlas = new int[a.pages.size()];
        GLES30.glGenTextures(atlas.length, atlas, 0);
        for (int i = 0; i < atlas.length; i++) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, atlas[i]);
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, a.pages.get(i), 0);
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D);
            texParams(GLES30.GL_LINEAR_MIPMAP_LINEAR);
        }
        boolean first = apps == null || apps.list.size() != a.list.size();
        apps = a;
        int n = a.list.size();
        if (hoverAmt.length != n) { hoverAmt = new float[n]; pressAmt = new float[n]; faceAmt = new float[n]; }
        hovered = -1; pressed = -1;
        if (first && !scrollInit) riseT0 = t;
        if (sortHold) {   // the new order is here: rise from under the water with it (bouncy entrance)
            sortHold = false;
            if (!tilesDown) downAmt = 0;
            riseT0 = t;
            Log.i(TAG, String.format("SORTHOLD rise at t=%.2f with %d apps, first: %s", t, a.list.size(), a.list.isEmpty() ? "-" : a.list.get(0).label));
        }
    }

    /** Back from a launched app (or freshly shown): everything rises out of the water again. */
    void resurface() {
        launching = -1; launchFired = false; launchHold = false;
        closeCard();
        riseT0 = t;
        flare = Math.max(flare, 0.5f);
    }

    // ---------------------------------------------------------------- input (GL thread)
    void dragBy(float fy) {    // fy = fraction of the panel height, + = finger moved down
        closeCard();
        float d = -fy * lastH / pitch;
        scroll += d;
        dragVel = dragVel * 0.6f + (d / Math.max(1e-3f, curDt)) * 0.4f;   // visual only (galaxy spin); the fling uses event times
    }

    /** Finger lifted. vy = panel heights per second (from the touch events' own times, + = down). */
    void dragEnd(float vy) {
        dragging = false;
        float v = -vy * lastH / pitch;                       // rows per second
        vel = Math.max(-14, Math.min(14, v)); dragVel = 0;
        Log.i(TAG, String.format("FLING %.2f rows/s (raw %.2f) from scroll %.2f", vel, v, scroll));
    }

    void wheel(float d) { closeCard(); vel = Math.max(-14, Math.min(14, vel - d * 3.2f)); }

    /** Index of the app tile under a window point (fractions), as seen from the centre eye, or -1. */
    int pick(float fx, float fy) {
        float gx = (fx - 0.5f) * lastW, gy = (0.5f - fy) * lastH;
        float[] inv = new float[16], o = new float[4], d = new float[4];
        int best = -1;
        float bestT = Float.MAX_VALUE;
        for (int k = 0; k < visN; k++) {
            if (!Matrix.invertM(inv, 0, visModel[k], 0)) continue;
            Matrix.multiplyMV(o, 0, inv, 0, new float[]{ce[0], ce[1], ce[2], 1}, 0);
            Matrix.multiplyMV(d, 0, inv, 0, new float[]{gx - ce[0], gy - ce[1], -ce[2], 0}, 0);
            if (Math.abs(d[2]) < 1e-7f) continue;
            float tt = -o[2] / d[2];
            if (tt <= 0) continue;
            float hx = o[0] + tt * d[0], hy = o[1] + tt * d[1];
            if (Math.abs(hx) <= visHalf[k] && Math.abs(hy) <= 0.5f && tt < bestT) { bestT = tt; best = visIdx[k]; }
        }
        return best;
    }

    // ---------------------------------------------------------------- a tile turned over (hold it; Jazzy 2026-12-06)
    // One at a time. It spins about its upright axis, slicing the water, pops forward, then grows so its back can be read.
    // takeApps() waits while card >= 0, so the index stays good and no tile moves under it.
    static final float CARD_S = 0.95f, TILE_D = 0.15f;   // seconds for spin + pop + grow; thickness of a tile + its back, in tile sizes
    volatile int card = -1;
    boolean cardOpen = false, cardMid = false;   // wanted side; passed edge-on this turn
    float cardAmt = 0, cardShutAt = -1, btnAmt = 0;
    int cardTex = 0, cardPress = -1;             // cardPress: what the finger went down on (-1 outside, 0 the card, 1 the button)
    TileBack cardInfo;

    void openCard(int i) {
        if (card >= 0 || apps == null || launching >= 0 || i < 0 || i >= apps.list.size()) return;
        card = i; cardOpen = true; cardMid = false; cardAmt = 0; cardShutAt = -1; cardInfo = null; btnAmt = 0; cardPress = -1;
        if (cardTex != 0) { GLES30.glDeleteTextures(1, new int[]{cardTex}, 0); cardTex = 0; }
        pressed = -1; hovered = -1; vel = 0;
        final Apps.App app = apps.list.get(i);
        tintColor = app.color;
        final boolean fav = app.pinned;
        new Thread(() -> {
            TileBack b;
            try { b = TileBack.load(act, app); }
            catch (Throwable e) { Log.e(TAG, "BACK load", e); b = new TileBack(); b.title = app.label; b.pkg = app.pkg; }
            final TileBack info = b;
            final Bitmap bm = b.draw(app.color, fav, aspect(app));
            act.gl.queueEvent(() -> {
                if (card < 0 || apps == null || apps.list.get(card) != app) { bm.recycle(); return; }   // gone meanwhile
                cardInfo = info; uploadCard(bm);
                StringBuilder sb = new StringBuilder("BACK " + app.label);
                for (String[] kv : info.rows) sb.append(" | ").append(kv[0]).append(": ").append(kv[1]);
                Log.i(TAG, sb.toString());
            });
        }, "tileback").start();
    }

    void closeCard() { if (cardOpen) { cardOpen = false; cardMid = false; cardShutAt = -1; } }

    /** Smooth 0..1 while v goes a..b. */
    static float phase(float v, float a, float b) { float u = Math.max(0, Math.min(1, (v - a) / (b - a))); return u * u * (3 - 2 * u); }

    static float aspect(Apps.App a) { return a.wide ? Apps.WIDE_ASPECT : 1; }

    void uploadCard(Bitmap bm) {
        if (cardTex == 0) { int[] id = new int[1]; GLES30.glGenTextures(1, id, 0); cardTex = id[0]; }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cardTex);
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bm, 0);
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D);
        texParams(GLES30.GL_LINEAR_MIPMAP_LINEAR);
        bm.recycle();
    }

    /** Favorite button: the star fills in right away; the tiles re-sort once the card has turned back. */
    void cardFavorite() {
        final Apps.App app = apps.list.get(card);
        final boolean pin = !app.pinned;
        for (Apps.App x : apps.list) if (x.pkg.equals(app.pkg) && x.cls.equals(app.cls)) x.pinned = pin;
        uploadCard(cardInfo.draw(app.color, pin, aspect(app)));
        float[] c = tileCentre(card);
        if (c != null) {
            rippleM(c[0], c[1], 1.2f);
            if (act.sounds != null) act.sounds.plop(spatial(c[0], c[1], 0));
        }
        flare = Math.max(flare, 0.6f);
        cardShutAt = t + 0.8f;
        act.runOnUiThread(() -> act.setPinned(app, pin));
    }

    void stepCard(float dt) {
        if (card < 0) return;
        if (tilesDown || sortHold) closeCard();
        if (cardShutAt >= 0 && t > cardShutAt) closeCard();
        float d = Math.min(dt, 0.05f) / CARD_S;
        // facts not read yet: wait just short of edge-on
        cardAmt = cardOpen ? Math.min(cardTex == 0 ? Math.max(cardAmt, 0.22f) : 1, cardAmt + d) : Math.max(0, cardAmt - d);
        if (!cardMid && (cardOpen ? cardAmt > 0.25f : cardAmt < 0.25f)) {   // edge-on: it cuts the water
            cardMid = true;
            float[] c = tileCentre(card);
            if (c != null) {
                rippleM(c[0], c[1], 1.1f);
                drips(c[0], c[1], 0.004f, 8); bubbles(c[0], c[1], -0.004f, 8);
                if (act != null && act.sounds != null) act.sounds.row(!cardOpen, spatial(c[0], c[1], 0), 0.8f);
            }
        }
        boolean over = cardOpen && cardAmt >= 1 && hoverFx >= 0 && cardHit(hoverFx, hoverFy) == 1;
        btnAmt += ((over || cardPress == 1 ? 1 : 0) - btnAmt) * (1 - (float) Math.exp(-dt * 14));
        if (!cardOpen && cardAmt <= 0) card = -1;
    }

    /** The back's own matrix: on the rear of tile matrix m, facing the other way. */
    static float[] backModel(float[] m) {
        float[] b = m.clone();
        Matrix.translateM(b, 0, 0, 0, -TILE_D);
        Matrix.rotateM(b, 0, 180, 0, 1, 0);
        return b;
    }

    /** What's under a window point: 1 the Favorite button, 0 the rest of the card, -1 outside. */
    int cardHit(float fx, float fy) {
        for (int k = 0; k < visN; k++) {
            if (visIdx[k] != card) continue;
            float[] h = hit(backModel(visModel[k]), fx, fy);
            if (h == null || Math.abs(h[0]) > visHalf[k] || Math.abs(h[1]) > 0.5f) return -1;
            float u = h[0] / (2 * visHalf[k]) + 0.5f, v = 0.5f - h[1];
            float[] b = TileBack.BTN;
            return u >= b[0] && u <= b[2] && v >= b[1] && v <= b[3] ? 1 : 0;
        }
        return -1;
    }

    /** Where the centre eye's ray through a window point meets a tile's face: local x, y (null = behind). */
    float[] hit(float[] m, float fx, float fy) {
        float[] inv = new float[16], o = new float[4], d = new float[4];
        if (!Matrix.invertM(inv, 0, m, 0)) return null;
        Matrix.multiplyMV(o, 0, inv, 0, new float[]{ce[0], ce[1], ce[2], 1}, 0);
        Matrix.multiplyMV(d, 0, inv, 0, new float[]{(fx - 0.5f) * lastW - ce[0], (0.5f - fy) * lastH - ce[1], -ce[2], 0}, 0);
        if (Math.abs(d[2]) < 1e-7f || -o[2] / d[2] <= 0) return null;
        float tt = -o[2] / d[2];
        return new float[]{o[0] + tt * d[0], o[1] + tt * d[1]};
    }

    void press(float fx, float fy) {
        boolean c = card >= 0;
        cardPress = c ? cardHit(fx, fy) : -1;
        if (c && cardPress >= 0) { pressed = -1; return; }
        pressed = c || launching >= 0 ? -1 : pick(fx, fy);   // a tile is turned over: taps beside it only turn it back
        if (pressed < 0) {   // tap the open water: a big slow ripple + a plop, and the fish nearby dart away
            // (Jazzy: lower frequency, higher amplitude) scale 1.7 = 1.7x the wavelength
            rippleSpan((fx - 0.5f) * lastW, (0.5f - fy) * lastH, 0, tapStrength, tapScale);
            if (act != null && act.sounds != null) act.sounds.plop(spatial((fx - 0.5f) * lastW, (0.5f - fy) * lastH, 0));
            aquarium.startle((fx - 0.5f) * lastW, (0.5f - fy) * lastH, 1f);
        }
    }

    void release(boolean tap) {
        if (card >= 0) {
            if (tap && cardOpen) {
                if (cardPress == 1 && cardInfo != null && cardAmt > 0.8f) cardFavorite();
                else closeCard();
            }
            cardPress = -1; pressed = -1;
            return;
        }
        if (tap && pressed >= 0 && launching < 0) startLaunch(pressed);
        pressed = -1;
    }

    void startLaunch(int i) {
        launching = i; launchT0 = t; launchFired = false; splashed = false;
        tintColor = apps.list.get(i).color;
    }

    // ---------------------------------------------------------------- frame
    float curDt = 0.016f, fps = 0;
    long fpsT0 = 0; int fpsN = 0;

    @Override
    public void onDrawFrame(GL10 unused) {
        long ns = System.nanoTime();
        float dt = lastNs == 0 ? 0.016f : Math.min(0.1f, (ns - lastNs) / 1e9f);
        lastNs = ns;
        curDt = dt;
        fpsN++;
        if (ns - fpsT0 > 5_000_000_000L) {   // frame rate, to logcat (tag Tidepool) every 5 s
            fps = fpsN * 1e9f / (ns - fpsT0); fpsN = 0; fpsT0 = ns;
            Log.i(TAG, String.format("FPS %.1f sea %.2f fish %d wakes %d buf %dx%d cpu %.2f ms wet %d skipped-under %d | %s", fps, aqua, aquarium.fish.size(), aquarium.wakeNext, bw, bh, cpuMs / Math.max(1, cpuN), wetRun, wetSkipSub, gpu.report()));
            wetRun = wetSkipSub = 0;
            cpuMs = 0; cpuN = 0;
        }
        t = (SystemClock.uptimeMillis() - start) / 1000f;
        gpu.frame();
        takeApps();
        int[] q = new int[1];
        android.opengl.EGLDisplay dpy = EGL14.eglGetCurrentDisplay();
        android.opengl.EGLSurface sur = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW);
        if (EGL14.eglQuerySurface(dpy, sur, EGL14.EGL_WIDTH, q, 0)) bw = q[0];
        if (EGL14.eglQuerySurface(dpy, sur, EGL14.EGL_HEIGHT, q, 0)) bh = q[0];

        gpu.begin(6);
        updateCamera();
        gpu.end();
        long ns0 = System.nanoTime();   // (the wait for a free window buffer happens before here: not CPU work)
        float[][] eyes = trackedEyes();
        if (eyes == null) eyes = new float[][]{{-ipd / 2, 0, dist}, {ipd / 2, 0, dist}};
        for (int k = 0; k < 3; k++) ce[k] = (eyes[0][k] + eyes[1][k]) / 2;
        {   // the head's right axis in window space (left eye -> right eye), for spatial sound
            float rx = eyes[1][0] - eyes[0][0], ry = eyes[1][1] - eyes[0][1], rz = eyes[1][2] - eyes[0][2];
            float rl = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
            if (rl > 1e-4f) { headR[0] = rx / rl; headR[1] = ry / rl; headR[2] = rz / rl; }
        }
        float eyeW = (bw >= 2 * w - 2) ? bw / 2f : bw;
        lastW = widthM; lastH = widthM * bh / eyeW;
        layout(lastW, lastH);
        animate(dt);
        gpu.begin(5);
        drawHeightmap(lastW, lastH);
        gpu.end();

        long ns1 = System.nanoTime();
        GLES30.glViewport(0, 0, bw, bh);
        GLES30.glClearColor(0, 0, 0, 1);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT | GLES30.GL_DEPTH_BUFFER_BIT);
        GLES30.glDisable(GLES30.GL_CULL_FACE);
        long ns2 = System.nanoTime();   // the first draw to the window waits for a free buffer (vsync): not counted
        for (int eye = 0; eye < 2; eye++) {
            GLES30.glViewport(eye * (bw / 2), 0, bw / 2, bh);
            float[] e = eyes[eye];
            drawEye(e[0], e[1], e[2], lastW, lastH, eye == 0);
        }
        if (shot) { shot = false; saveShot(); }
        cpuMs += (ns1 - ns0 + System.nanoTime() - ns2) / 1e6; cpuN++;
    }

    /** The water height over the whole panel (+ a margin), ~1 mm per texel, once per frame -> hmTex (R16F, mm). */
    void drawHeightmap(float W, float H) {
        float mx = W / 2 + 0.01f, my = H / 2 + 0.01f;
        int tw = Math.min(1024, Math.round(mx * 2 / 0.001f)), th = Math.min(1024, Math.round(my * 2 / 0.001f));
        if (Math.abs(tw - hmW) > 8 || Math.abs(th - hmH) > 8 || hmW == 0) {
            hmW = tw; hmH = th;
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, hmTex);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16F, hmW, hmH, 0, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, null);
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D);
            texParams(GLES30.GL_LINEAR_MIPMAP_LINEAR);   // mips: far fish read a smoothed slope
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, hmFbo);
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, hmTex, 0);
            int st = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER);
            Log.i(TAG, "heightmap " + hmW + "x" + hmH + (st == GLES30.GL_FRAMEBUFFER_COMPLETE ? " ok" : " INCOMPLETE 0x" + Integer.toHexString(st)));
        }
        // keep the texel grid fixed while the panel size is the same (texel = extent / size)
        hmHalfX = mx; hmHalfY = my;
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, hmFbo);
        GLES30.glViewport(0, 0, hmW, hmH);
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_BLEND);
        GLES30.glUseProgram(hmProg);
        GLES30.glUniform1f(U(hmProg, "uTime"), t);
        GLES30.glUniform2f(U(hmProg, "uHmHalf"), mx, my);
        uploadRipples(hmProg);
        quad.draw();
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2);   // unit 2 = the heightmap, for everyone, all frame
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, hmTex);
        if (aqua > 0.01f) GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D);   // only the fish use the mips
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
    }

    /** Point a program at the heightmap (unit 2). */
    void bindHm(int p) {
        GLES30.glUniform1i(U(p, "uHm"), 2);
        GLES30.glUniform2f(U(p, "uHmK"), 0.5f / hmHalfX, 0.5f / hmHalfY);
    }

    /** Cached uniform locations (glGetUniformLocation is a JNI + driver string lookup; this ran ~100x a frame). */
    static final java.util.HashMap<Integer, java.util.HashMap<String, Integer>> ULOC = new java.util.HashMap<>();
    static int U(int prog, String name) {
        java.util.HashMap<String, Integer> m = ULOC.get(prog);
        if (m == null) { m = new java.util.HashMap<>(); ULOC.put(prog, m); }
        Integer l = m.get(name);
        if (l == null) { l = GLES30.glGetUniformLocation(prog, name); m.put(name, l); }
        return l;
    }

    /** Grid + drum geometry from the panel size (tiles scale with the window so they always fit). */
    void layout(float W, float H) {
        if (!(W >= 0.15f)) W = 0.15f;   // never let pitch go <= 0 (also catches NaN)
        if (!(H >= 0.1f)) H = 0.1f;
        int n = apps == null ? 0 : apps.list.size();
        float margin = 0.02f + 0.03f * W;                 // keep clear of the 2 cm bevel
        float aspect = W / H;
        cols = Math.max(3, Math.min(8, Math.round(aspect * 3.1f)));
        pitch = (W - 2 * margin) / cols;
        size = pitch * SIZE_K;
        pop = size * 0.2f;
        drumR = Math.max(H * 0.8f, pitch * 2.5f);
        // flow: wide tiles take two columns; each row is centred. A wide tile left ALONE in its row
        // grows (keeping its shape) to span the whole row, and that row gets taller on the drum.
        if (tRow.length != n) { tRow = new int[n]; tX = new float[n]; tPos = new float[n]; tScale = new float[n]; }
        // full row width with the usual gaps, over a wide tile's width (= pitch + size); capped so it fits the panel
        float big = Math.max(1, Math.min(((cols - 1) * pitch + size) / (pitch + size), (H - 2 * margin) * 0.85f / size));
        java.util.ArrayList<Float> rp = new java.util.ArrayList<>();
        int row = 0, used = 0, rowStart = 0;
        float pos = 0, prevHalf = 0;
        for (int i = 0; i <= n; i++) {
            int u = i < n ? (apps.list.get(i).wide && cols >= 2 ? 2 : 1) : 0;
            if (i == n || used + u > cols || (used > 0 && apps.list.get(i).rowBreak)) {   // close the row: centre it
                if (i > rowStart) {
                    boolean alone = i - rowStart == 1 && apps.list.get(rowStart).wide && cols > 2;
                    float f = alone ? big : 1;
                    float half = (1 + (f - 1) * SIZE_K) / 2;   // row height in pitches: tile grows, gap stays
                    pos += row == 0 ? 0 : prevHalf + half;
                    prevHalf = half;
                    rp.add(pos);
                    float off = -used / 2f;
                    float acc = 0;
                    for (int k = rowStart; k < i; k++) {
                        int uk = apps.list.get(k).wide && cols >= 2 ? 2 : 1;
                        tX[k] = alone ? 0 : (off + acc + uk / 2f) * pitch; tRow[k] = row; acc += uk;
                        tPos[k] = pos; tScale[k] = f;
                    }
                }
                if (i == n) break;
                row++; used = 0; rowStart = i;
            }
            used += u;
        }
        rows = rp.size();
        if (n > 0) {   // log when the set of grown (lone wide) tiles changes
            StringBuilder sig = new StringBuilder();
            for (int k = 0; k < n; k++) if (tScale[k] > 1) sig.append(' ').append(apps.list.get(k).label).append(" x").append(String.format("%.2f", tScale[k])).append(" @").append(String.format("%.2f", tPos[k]));
            String g = cols + "c" + sig;
            if (!g.equals(lastGrowSig)) { lastGrowSig = g; Log.i(TAG, "LAYOUT cols " + cols + " rows " + rp.size() + " grown:" + (sig.length() == 0 ? " none" : sig)); }
        }
        rowPos = new float[rows];
        for (int r = 0; r < rows; r++) rowPos[r] = rp.get(r);
        float vh = Math.max(0, (H / 2 - margin - size / 2) / pitch);
        lo = 0;                                           // top row can come all the way to the centre
        hi = rows == 0 ? 0 : rowPos[rows - 1];            // ...and so can the bottom row
        if (!scrollInit && n > 0) { scroll = Math.min(vh, hi / 2f); scrollInit = true; }
    }

    /** The row centre nearest to scroll position p (rows can have different heights). */
    float nearestRow(float p) {
        float best = Math.round(p), bd = Float.MAX_VALUE;
        for (float r : rowPos) { float d = Math.abs(r - p); if (d < bd) { bd = d; best = r; } }
        return best;
    }

    /** The calorie tracker screen is up: every tile sinks under the water (and rises again when it closes). */
    volatile boolean tilesDown = false;
    float downAmt = 0;
    /** A re-sort / restyle is loading: the tiles sink and stay under until the new list arrives (takeApps), then
     *  rise in the new order (Jazzy: they used to come back up unsorted and then jump). GL thread only. */
    boolean sortHold = false;
    float sortHoldUntil = 0;

    void holdForReload() {
        sortHold = true;
        sortHoldUntil = t + 8;   // safety: never stay under forever if loading fails
        flare = Math.max(flare, 0.6f);
        Log.i(TAG, String.format("SORTHOLD under at t=%.2f", t));
    }

    void animate(float dt) {
        if (sortHold && t > sortHoldUntil) { sortHold = false; riseT0 = t; }
        boolean down = tilesDown || sortHold;
        downAmt += ((down ? 1 : 0) - downAmt) * (1 - (float) Math.exp(-dt * (down ? 3.2f : 2.6f)));
        if (!dragging) {
            scroll += vel * dt;
            vel *= (float) Math.exp(-dt * 3.0f);
            if (scroll < lo || scroll > hi) {                 // rubber band
                float tgt = scroll < lo ? lo : hi;
                scroll += (tgt - scroll) * (1 - (float) Math.exp(-dt * 10));
                vel *= (float) Math.exp(-dt * 8);
            } else if (Math.abs(vel) < 1.2f) {                // settle on a row
                float tgt = Math.max(lo, Math.min(hi, nearestRow(scroll)));
                scroll += (tgt - scroll) * (1 - (float) Math.exp(-dt * 7));
                vel *= (float) Math.exp(-dt * 6);
            }
        }
        float spin = dragging ? dragVel : vel;
        galYaw += dt * (0.12f + spin * 0.35f + flare * 2.5f);
        flare *= (float) Math.exp(-dt * 1.4f);
        stepParticles(dt);
        stepSea(dt);
        stepCard(dt);
        // hover follows the pointer
        int hv = -1;
        if (!dragging && hoverFx >= 0 && launching < 0 && card < 0) hv = pick(hoverFx, hoverFy);
        if (hv != hovered) {
            hovered = hv;
            if (hv >= 0 && apps != null) {
                tintColor = apps.list.get(hv).color;
                float[] c = tileCentre(hv);
                if (c != null) rippleM(c[0], c[1], 0.35f);   // a little ring where it lifts
            }
        }
        for (int i = 0; i < hoverAmt.length; i++) {
            hoverAmt[i] += ((i == hovered ? 1 : 0) - hoverAmt[i]) * (1 - (float) Math.exp(-dt * 12));
            pressAmt[i] += ((i == pressed ? 1 : 0) - pressAmt[i]) * (1 - (float) Math.exp(-dt * 18));
            boolean face = i == hovered || i == pressed || i == launching || i == card;
            faceAmt[i] += ((face ? 1 : 0) - faceAmt[i]) * (1 - (float) Math.exp(-dt * (face ? 9 : 6)));
        }
        tintAmt += ((hovered >= 0 || launching >= 0 || card >= 0 ? 1 : 0) - tintAmt) * (1 - (float) Math.exp(-dt * 3));
        if (launching >= 0) {
            float u = (t - launchT0) / 0.8f;
            if (u > 0.22f && !splashed) {                      // it hits the water
                splashed = true;
                float[] c = tileCentre(launching);
                if (c != null) { rippleM(c[0], c[1], 1.6f); rippleM(c[0] + 0.004f, c[1] - 0.003f, 0.9f); aquarium.startle(c[0], c[1], 1.5f);
                    if (act != null && act.sounds != null) act.sounds.dive(spatial(c[0], c[1], 0)); }
                flare = 1;
            }
            if (u >= 1 && !launchFired && apps != null) {
                launchFired = true; launchHold = true;
                final Apps.App app = apps.list.get(launching);
                act.runOnUiThread(() -> act.launch(app));
            }
        }
    }

    void stepSea(float dt) {
        float tgt = aquaTarget;
        if (tgt < aqua && !camValid && aquaWait < 3) { aquaWait += dt; tgt = aqua; }   // wait for the room's first frame
        else if (tgt >= aqua) aquaWait = 0;
        float sp = dt / 1.2f;
        aqua = tgt > aqua ? Math.min(tgt, aqua + sp) : Math.max(tgt, aqua - sp);
        float ka = eyeAvgInit ? 1 - (float) Math.exp(-dt / 4) : 1;
        eyeAvgInit = true;
        for (int k = 0; k < 3; k++) eyeAvg[k] += (ce[k] - eyeAvg[k]) * ka;
        double th = Math.atan2(eyeAvg[1], Math.max(0.1f, eyeAvg[2]));
        seaC = (float) Math.cos(th); seaS = (float) Math.sin(th);
        if (aqua <= 0) return;
        if (fishOn) aquarium.step(dt, t, lastW, lastH, ce); else aquarium.liveN = 0;
        // now and then a stream of bubbles rises from somewhere below the window
        streamT -= dt;
        if (streamT <= 0 && streamLeft <= 0) {
            streamT = 3 + rnd.nextFloat() * 6;
            streamLeft = 2 + rnd.nextFloat() * 3;
            sz = -0.25f - rnd.nextFloat() * 1.0f;
            sx = (rnd.nextFloat() * 2 - 1) * aquarium.halfW(sz) * 0.85f;
            sy = -aquarium.halfH(sz) - 0.03f;
        }
        if (streamLeft > 0) {
            streamLeft -= dt; streamEmit -= dt;
            if (streamEmit <= 0) {
                streamEmit = 0.06f + rnd.nextFloat() * 0.12f;
                float life = (2 * aquarium.halfH(sz) + 0.1f) / 0.07f;
                spawn(2, sx + (rnd.nextFloat() - .5f) * 0.01f, sy, sz, 0, 0.05f + rnd.nextFloat() * 0.03f, 0, life,
                      0.7f + rnd.nextFloat() * 1.3f);
            }
        }
    }

    /** Where tile i would sit right now (centre, window metres), ignoring hover/press. */
    float[] tileCentre(int i) {
        for (int k = 0; k < visN; k++) if (visIdx[k] == i) return new float[]{visModel[k][12], visModel[k][13]};
        return null;
    }

    final float[] proj = new float[16], view = new float[16], model = new float[16],
            vp = new float[16], mvp = new float[16];

    void drawEye(float ex, float ey, float ez, float W, float H, boolean recordVis) {
        float n = 0.02f, f = 30f, k = n / ez;
        Matrix.frustumM(proj, 0, (-W / 2 - ex) * k, (W / 2 - ex) * k, (-H / 2 - ey) * k, (H / 2 - ey) * k, n, f);
        Matrix.setIdentityM(view, 0);
        Matrix.translateM(view, 0, -ex, -ey, -ez);
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0);
        int sk = skip;
        if (recordVis) gpu.begin(0);
        if ((sk & 1) == 0) drawWater(W, H, ex, ey, ez);
        if (recordVis) gpu.begin(1);
        if ((sk & 2) == 0 && fishOn) aquarium.draw(vp, ex, ey, ez, t, aqua, seaC, seaS, W, H, 0.02f);
        if (recordVis) gpu.begin(2);
        if ((sk & 4) == 0 && galaxyOn) drawGalaxy(ex, ey, ez, H);
        if (recordVis) gpu.begin(3);
        drawTiles(ex, ey, ez, W, H, recordVis, (sk & 8) == 0);
        if (recordVis) gpu.begin(4);
        if ((sk & 16) == 0) drawParticles(ex, ey, ez, H);
        gpu.end();
    }

    // ---------------------------------------------------------------- tiles
    static final java.util.Comparator<float[]> BY_Z = (a, b) -> Float.compare(a[1], b[1]);
    void drawTiles(float ex, float ey, float ez, float W, float H, boolean recordVis, boolean really) {
        if (apps == null || atlas.length == 0) { if (recordVis) visN = 0; return; }
        int n = apps.list.size();
        float dth = pitch / drumR;
        float maxTh = Math.min(1.3f, (H / 2 + pitch * 1.2f) / drumR);
        // collect visible tiles, far first
        ArrayList<float[]> draws = new ArrayList<>();   // {index, z, model...}
        int vis = 0;
        if (recordVis && prevZ.length != n) { prevZ = new float[n]; java.util.Arrays.fill(prevZ, Float.NaN); }
        if (wetT0.length != n) { wetT0 = new float[n]; java.util.Arrays.fill(wetT0, -99); }
        java.util.HashMap<Integer, float[]> cross = recordVis ? new java.util.HashMap<>() : null;   // row*2+dir -> minx,maxx,y,z,speed
        for (int i = 0; i < n; i++) {
            if (i >= tRow.length) break;
            int row = tRow[i];
            float th = (scroll - tPos[i]) * dth;
            float grow = tScale[i];
            if (Math.abs(th) > maxTh + (grow - 1) * size * 0.5f / drumR) { if (recordVis) prevZ[i] = Float.NaN; continue; }
            float x = tX[i];
            boolean wide = apps.list.get(i).wide;
            float y = drumR * (float) Math.sin(th);
            float z = pop - drumR * (1 - (float) Math.cos(th));
            // hovered/pressed off the centre row: pull out of the water along the line of sight (so it stays under
            // the pointer) and turn flat to face the window, like a hovered centre-row tile (Jazzy)
            float fa = i < faceAmt.length ? faceAmt[i] : 0, rotTh = th;
            if (fa > 0.001f) {
                float fe = fa * fa * (3 - 2 * fa);
                float zf = z + (pop - z) * fe;
                float k = (ce[2] - zf) / Math.max(0.05f, ce[2] - z);
                x = ce[0] + (x - ce[0]) * k;
                y = ce[1] + (y - ce[1]) * k;
                z = zf;
                rotTh = th * (1 - fe);
            }
            // tracker screen up: sink below the surface, staggered from the centre outwards (splashes + bubbles for free)
            float dk = Math.max(0, Math.min(1, downAmt * 1.35f - 0.035f * Math.abs(x / pitch) - 0.025f * Math.abs(tPos[i] - scroll)));
            z -= dk * dk * (0.14f + size * 1.1f);
            // entrance: rise out of the water, staggered from the centre outwards
            float delay = 0.05f * Math.abs(tPos[i] - scroll) + 0.035f * Math.abs(x / pitch);
            float r = Math.max(0, Math.min(1, (t - riseT0 - delay) / 0.7f));
            float e = r >= 1 ? 1 : 1 + 2.2f * (float) Math.pow(r - 1, 3) + 1.2f * (float) Math.pow(r - 1, 2);   // ease-out-back
            z -= (1 - e) * 0.11f;
            // floating: a gentle bob on the water
            z += (float) Math.sin(t * 1.25f + i * 0.73f) * 0.0012f;
            float tilt = (float) Math.sin(t * 0.9f + i * 1.7f) * 1.2f;
            z += hoverAmt[i] * size * 0.18f - pressAmt[i] * size * 0.12f;
            if (i == launching) {
                float u = (t - launchT0) / 0.8f;
                if (u < 0.22f) z += size * 0.22f * (float) Math.sin(u / 0.22f * Math.PI / 2);   // little hop up...
                else z += size * 0.22f - (float) Math.pow((u - 0.22f) / 0.78f, 1.6) * (0.12f + size * 0.22f);   // ...and dive
                if (launchHold) z = -0.2f;
            }
            float sc = size * grow * (1 + hoverAmt[i] * 0.06f);
            float turn = 0;
            if (i == card) {   // spin in place, pop forward, then grow (Jazzy): never through the other tiles
                float spin = phase(cardAmt, 0, 0.5f), out = phase(cardAmt, 0.42f, 0.70f), big = phase(cardAmt, 0.60f, 1);
                float as = aspect(apps.list.get(i));
                float S = Math.min(Math.min(size * 2.6f, H * 0.68f), W * 0.80f / as);
                // spinning: back on its own spot of the drum (the hover pull leans off-centre rows over their neighbours)
                float home = phase(cardAmt, 0, 0.12f);
                x += (tX[i] - x) * home;
                y += (drumR * (float) Math.sin(th) - y) * home;
                // out: far enough that even the rear of the full-size card floats in front of every other tile
                z += (pop + TILE_D * S + 0.012f - z) * out;
                // grow, nudged in from the panel's edges
                float mx = Math.max(0, W / 2 - S * as / 2 - 0.08f * W), my = Math.max(0, H / 2 - S / 2 - 0.13f * H);
                x += (Math.max(-mx, Math.min(mx, x)) - x) * big;
                y += (Math.max(-my, Math.min(my, y)) - y) * big;
                sc += (S - sc) * big;
                tilt *= 1 - 0.7f * out;
                turn = 180 * spin;
            }
            float[] m = new float[16];
            Matrix.setIdentityM(m, 0);
            Matrix.translateM(m, 0, x, y, z);
            Matrix.rotateM(m, 0, (float) Math.toDegrees(-rotTh), 1, 0, 0);
            Matrix.rotateM(m, 0, tilt, 0, 1, 0.3f);
            Matrix.scaleM(m, 0, sc, sc, sc);
            if (turn > 0) {   // about the middle of its thickness, so the back ends up where the front was
                Matrix.translateM(m, 0, 0, 0, -TILE_D / 2);
                Matrix.rotateM(m, 0, turn, 0, 1, 0);
                Matrix.translateM(m, 0, 0, 0, TILE_D / 2);
            }
            if (recordVis) {   // did it just pass through the water surface?
                float pz = prevZ[i];
                if (!Float.isNaN(pz) && (pz >= 0) != (z >= 0) && !(launchHold && i == launching)) {
                    if (z >= 0) wetT0[i] = t;   // surfaced: wet
                    int key = row * 2 + (z < 0 ? 1 : 0);
                    float[] c = cross.get(key);
                    float sp = Math.abs(z - pz) / Math.max(1e-3f, curDt);
                    float hw = wide ? size * (Apps.WIDE_ASPECT * grow - 1) / 2 : 0;   // extra reach of a wide tile
                    if (c == null) cross.put(key, new float[]{x - hw, x + hw, y, z, sp, i == launching ? 1 : 0});
                    else { c[0] = Math.min(c[0], x - hw); c[1] = Math.max(c[1], x + hw); c[4] = Math.max(c[4], sp); }
                }
                prevZ[i] = z;
            }
            if (recordVis && vis < visIdx.length && z > -0.06f) {
                visIdx[vis] = i; visHalf[vis] = wide ? Apps.WIDE_ASPECT / 2 : 0.5f;
                System.arraycopy(m, 0, visModel[vis], 0, 16); vis++;
            }
            if (z < -0.1f) continue;   // fully under: invisible
            float[] d = new float[18];
            d[0] = i; d[1] = z;
            System.arraycopy(m, 0, d, 2, 16);
            draws.add(d);
        }
        if (recordVis) {
            visN = vis;
            for (java.util.Map.Entry<Integer, float[]> en : cross.entrySet()) {
                float[] c = en.getValue();
                boolean down = (en.getKey() & 1) == 1;
                float cx = (c[0] + c[1]) / 2, half = (c[1] - c[0]) / 2 + size * 0.42f;
                rippleSpan(cx, c[2], half, Math.max(0.45f, Math.min(1.5f, c[4] * 18)), 0.8f);
                int per = c[5] > 0 ? 18 : 5;   // the launched tile gets a big burst
                if (c[5] == 0 && act != null && act.sounds != null)   // (the launched tile has its own dive sound)
                    act.sounds.row(down, spatial(cx, c[2], 0), Math.max(0, Math.min(1, (c[4] * 18 - 0.45f) / 1.05f)));
                // one burst per column across the row; bounded no matter what pitch/c hold (a bad pitch once spun forever)
                int cols2 = pitch > 1e-3f ? (int) Math.min(64, Math.max(0, Math.floor((c[1] - c[0]) / pitch + 1e-3f) + 1)) : 1;
                for (int q = 0; q < cols2; q++) {
                    float xx = c[0] + q * Math.max(pitch, 0);
                    if (down) bubbles(xx, c[2], -0.004f, per); else drips(xx, c[2], 0.004f, per);
                }
            }
        }
        if (!really) return;
        java.util.Collections.sort(draws, BY_Z);
        GLES30.glUseProgram(tileProg);
        int uMVP = U(tileProg, "uMVP"), uModel = U(tileProg, "uModel");
        int uCell = U(tileProg, "uCell"), uColor = U(tileProg, "uColor");
        int uHover = U(tileProg, "uHover"), uWet = U(tileProg, "uWet"), uAspect = U(tileProg, "uAspect");
        GLES30.glUniform3f(U(tileProg, "uEye"), ex, ey, ez);
        GLES30.glUniform1f(U(tileProg, "uTime"), t);
        GLES30.glUniform1f(U(tileProg, "uAlpha"), 1);
        GLES30.glUniform1f(U(tileProg, "uChrome"), chrome);
        GLES30.glUniform1f(U(tileProg, "uHasCam"), camValid && aqua < 0.5f ? 1 : 0);
        GLES30.glUniform1i(U(tileProg, "uAtlas"), 0);
        GLES30.glUniform1i(U(tileProg, "uCam"), 1);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, clearTex);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glEnable(GLES30.GL_DEPTH_TEST);
        GLES30.glDepthMask(true);
        GLES30.glEnable(GLES30.GL_BLEND);
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA);
        bindHm(tileProg);
        int uRefl = U(tileProg, "uRefl");
        float cs = (float) Apps.CELL / Apps.PAGE;
        // reflections first: each tile mirrored through the water plane (z -> -z), no depth writes
        GLES30.glUniform1f(uRefl, 1);
        GLES30.glDepthMask(false);
        int boundPage = -1;
        for (float[] d : draws) {
            if (d[1] < -0.01f) continue;
            int i = (int) d[0];
            Apps.App app = apps.list.get(i);
            if (app.page != boundPage) { boundPage = app.page; GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, atlas[app.page]); }
            System.arraycopy(d, 2, model, 0, 16);
            for (int k = 2; k < 16; k += 4) model[k] = -model[k];   // mirror: negate the z row
            Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
            GLES30.glUniformMatrix4fv(uMVP, 1, false, mvp, 0);
            GLES30.glUniformMatrix4fv(uModel, 1, false, model, 0);
            GLES30.glUniform4f(uCell, (app.cell % Apps.PER_ROW) * cs, (app.cell / Apps.PER_ROW) * cs, cs * (app.wide ? 2 : 1), cs);
            int c = app.color;
            GLES30.glUniform3f(uColor, ((c >> 16) & 255) / 255f, ((c >> 8) & 255) / 255f, (c & 255) / 255f);
            GLES30.glUniform1f(uHover, 0);
            (app.wide ? tileWide : tile).draw();
        }
        GLES30.glDepthMask(true);
        GLES30.glUniform1f(uRefl, 0);
        for (float[] d : draws) {
            int i = (int) d[0];
            Apps.App app = apps.list.get(i);
            if (app.page != boundPage) { boundPage = app.page; GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, atlas[app.page]); }
            System.arraycopy(d, 2, model, 0, 16);
            Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
            GLES30.glUniformMatrix4fv(uMVP, 1, false, mvp, 0);
            GLES30.glUniformMatrix4fv(uModel, 1, false, model, 0);
            GLES30.glUniform4f(uCell, (app.cell % Apps.PER_ROW) * cs, (app.cell / Apps.PER_ROW) * cs, cs * (app.wide ? 2 : 1), cs);
            int c = app.color;
            GLES30.glUniform3f(uColor, ((c >> 16) & 255) / 255f, ((c >> 8) & 255) / 255f, (c & 255) / 255f);
            GLES30.glUniform1f(uHover, hoverAmt[i]);
            // fully under the water (even at a wave crest): no bead logic at all
            float zTop = model[14] + Math.abs(model[2]) * (app.wide ? Apps.WIDE_ASPECT / 2 : 0.5f)
                    + Math.abs(model[6]) * 0.5f + Math.max(0, -model[10] * 0.11f);
            boolean wetOn = wetFx && zTop > -0.012f && t - wetT0[i] < 3.5f;
            GLES30.glUniform1f(uWet, wetOn ? t - wetT0[i] : 99);
            if (recordVis) { if (wetOn) wetRun++; else if (zTop <= -0.012f && t - wetT0[i] < 3.5f) wetSkipSub++; }
            GLES30.glUniform1f(uAspect, app.wide ? Apps.WIDE_ASPECT : 1);
            (app.wide ? tileWide : tile).draw();
            if (i == card && cardTex != 0) {
                float[] bm = backModel(model);
                Matrix.multiplyMM(mvp, 0, vp, 0, bm, 0);
                GLES30.glUniformMatrix4fv(uMVP, 1, false, mvp, 0);
                GLES30.glUniformMatrix4fv(uModel, 1, false, bm, 0);
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cardTex);
                boundPage = -1;
                GLES30.glUniform4f(uCell, 0, 0, 1, 1);
                GLES30.glUniform1f(uHover, 0);
                GLES30.glUniform1f(uWet, 99);   // dry: it's for reading
                GLES30.glUniform4fv(U(tileProg, "uBtn"), 1, TileBack.BTN, 0);
                GLES30.glUniform1f(U(tileProg, "uBtnAmt"), btnAmt);
                (app.wide ? backWide : back).draw();
                GLES30.glUniform1f(U(tileProg, "uBtnAmt"), 0);
            }
        }
        GLES30.glDisable(GLES30.GL_BLEND);
    }

    // ---------------------------------------------------------------- galaxy
    void drawGalaxy(float ex, float ey, float ez, float H) {
        Matrix.setIdentityM(model, 0);
        Matrix.translateM(model, 0, 0, 0, -0.42f);
        Matrix.rotateM(model, 0, (float) Math.toDegrees(galPitch) + 22, 1, 0, 0);
        Matrix.rotateM(model, 0, (float) Math.toDegrees(galYaw), 0, 1, 0);
        float s = 0.22f * (1 + flare * 0.12f);
        Matrix.scaleM(model, 0, s, s, s);
        Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
        GLES30.glUseProgram(ptProg);
        GLES30.glUniformMatrix4fv(U(ptProg, "uVP"), 1, false, vp, 0);
        GLES30.glUniform1f(U(ptProg, "uTime"), t);
        GLES30.glUniform4fv(U(ptProg, "uWake"), Aquarium.WAKES, aquarium.wake, 0);
        GLES30.glUniform4fv(U(ptProg, "uWakeD"), Aquarium.WAKES, aquarium.wakeD, 0);
        GLES30.glUniform4fv(U(ptProg, "uLive"), Aquarium.LIVE, aquarium.live, 0);
        GLES30.glUniform4fv(U(ptProg, "uLiveD"), Aquarium.LIVE, aquarium.liveD, 0);
        GLES30.glUniform1i(U(ptProg, "uLiveN"), aqua > 0 ? aquarium.liveN : 0);
        GLES30.glUniformMatrix4fv(U(ptProg, "uModel"), 1, false, model, 0);
        GLES30.glUniform3f(U(ptProg, "uEye"), ex, ey, ez);
        GLES30.glUniform1f(U(ptProg, "uSize"), 0.0025f * bh * ez / H);
        int c = tintColor;
        GLES30.glUniform3f(U(ptProg, "uTint"), ((c >> 16) & 255) / 255f, ((c >> 8) & 255) / 255f, (c & 255) / 255f);
        GLES30.glUniform1f(U(ptProg, "uTintAmt"), tintAmt * 0.45f);
        GLES30.glUniform1f(U(ptProg, "uGain"), 0.85f + flare * 0.9f);
        GLES30.glEnable(GLES30.GL_BLEND);
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE);
        GLES30.glEnable(GLES30.GL_DEPTH_TEST);
        GLES30.glDepthMask(false);
        GLES30.glBindVertexArray(particles.vao);
        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, particles.count);
        GLES30.glDepthMask(true);
        GLES30.glDisable(GLES30.GL_BLEND);
    }

    // ---------------------------------------------------------------- water (Stereo Window's frost pass)
    /** New camera frame -> clearTex + mips; the camera pose comes from the runtime at capture time. */
    void updateCamera() {
        if (cam == null || !cam.frameReady) return;
        cam.frameReady = false;
        try { cam.st.updateTexImage(); } catch (Throwable e) { return; }
        cam.st.getTransformMatrix(texM);
        long ts = cam.st.getTimestamp(), nNow = System.nanoTime(), rNow = SystemClock.elapsedRealtimeNanos();
        long capture;
        if (Math.abs(nNow - ts) < 1_000_000_000L) capture = ts;
        else if (Math.abs(rNow - ts) < 1_000_000_000L) capture = ts - (rNow - nNow);
        else capture = nNow - 45_000_000L;
        frostHeadValid = HeadTracker.poseAt(capture, frostHead);
        camTiming = String.format("cam age %.1f ms %s", (nNow - capture) / 1e6, frostHeadValid ? "(runtime pose)" : "(no pose)");
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_BLEND);
        GLES30.glViewport(0, 0, CLEAR_RES, CLEAR_RES);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, clearFbo);
        GLES30.glUseProgram(oesProg);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(0x8D65, oesTex);
        GLES30.glUniform1i(U(oesProg, "uCam"), 0);
        GLES30.glUniformMatrix4fv(U(oesProg, "uTexM"), 1, false, texM, 0);
        quad.draw();
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, clearTex);
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        camValid = true;
    }

    void drawWater(float W, float H, float ex, float ey, float ez) {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDepthMask(false);
        GLES30.glUseProgram(frostProg);
        int p = frostProg;
        GLES30.glUniformMatrix4fv(U(p, "uVP"), 1, false, vp, 0);
        GLES30.glUniform2f(U(p, "uHalf"), W / 2, H / 2);
        GLES30.glUniform1f(U(p, "uTime"), t);
        GLES30.glUniform1f(U(p, "uAqua"), aqua);
        GLES30.glUniform1f(U(p, "uFloorY"), FLOOR_Y);
        GLES30.glUniform3f(U(p, "uEyeW"), ex, ey, ez);
        GLES30.glUniform3f(U(p, "uEyeAvg"), eyeAvg[0], eyeAvg[1], eyeAvg[2]);
        GLES30.glUniform2f(U(p, "uSeaRot"), seaC, seaS);
        GLES30.glUniform1f(U(p, "uTint"), waterTint);
        tintUniforms(p);
        GLES30.glUniform1f(U(p, "uAmp"), camAmp);
        GLES30.glUniform1f(U(p, "uGlow"), bevelGlow);
        boolean ok = camValid && haveReal && (lastFlags & 12) == 12;
        GLES30.glUniform1f(U(p, "uHasCam"), ok && aqua < 1 ? 1 : 0);
        if (ok) {
            float[] q = {realWin[3], realWin[4], realWin[5], realWin[6]};
            float[] R = qrot(q, 0, 1, 0, 0), U = qrot(q, 0, 0, 1, 0), N = qrot(q, 0, 0, 0, 1);
            float ox = realWin[0], oy = realWin[1], oz = realWin[2];
            GLES30.glUniform3f(U(p, "uWinO"), ox, oy, oz);
            GLES30.glUniform3f(U(p, "uWinR"), R[0], R[1], R[2]);
            GLES30.glUniform3f(U(p, "uWinU"), U[0], U[1], U[2]);
            GLES30.glUniform3f(U(p, "uWinN"), N[0], N[1], N[2]);
            GLES30.glUniform3f(U(p, "uEye"),
                    ox + R[0] * ex + U[0] * ey + N[0] * ez, oy + R[1] * ex + U[1] * ey + N[1] * ez,
                    oz + R[2] * ex + U[2] * ey + N[2] * ez);
            float[] ch = frostHeadValid ? frostHead : new float[]{pose[7], pose[8], pose[9], pose[10], pose[11], pose[12], pose[13]};
            GLES30.glUniform3f(U(p, "uCamHead"), ch[4], ch[5], ch[6]);
            GLES30.glUniformMatrix3fv(U(p, "uHeadInv"), 1, false, qmat(ch, 0), 0);
            float[] L = qmat(cam.lensQ, 0);
            float[] Lc = {L[0], L[3], L[6], L[1], L[4], L[7], L[2], L[5], L[8]};
            GLES30.glUniformMatrix3fv(U(p, "uLensR"), 1, false, Lc, 0);
            GLES30.glUniform3f(U(p, "uLensT"), cam.lensT[0], cam.lensT[1], cam.lensT[2]);
            GLES30.glUniform4f(U(p, "uIntr"), cam.intr[0] * CAM_ZOOM, cam.intr[1] * CAM_ZOOM, cam.intr[2], cam.intr[3]);
            GLES30.glUniform1f(U(p, "uSceneDepth"), 100f);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, clearTex);
            GLES30.glUniform1i(U(p, "uBlur"), 0);
        }
        GLES30.glUniform1f(U(p, "uRefr"), 0.075f);
        GLES30.glUniform1f(U(p, "uWaterBlur"), 0.5f);
        GLES30.glUniform1f(U(p, "uBevel"), 0.02f);
        bindHm(p);
        quad.draw();
        GLES30.glDepthMask(true);
        GLES30.glEnable(GLES30.GL_DEPTH_TEST);
    }

    final float[] ripU = new float[64], ripPU = new float[32];

    void uploadRipples(int p) {
        synchronized (rip) { System.arraycopy(rip, 0, ripU, 0, 64); System.arraycopy(ripP, 0, ripPU, 0, 32); }
        GLES30.glUniform4fv(U(p, "uRip"), 16, ripU, 0);
        GLES30.glUniform2fv(U(p, "uRipP"), 16, ripPU, 0);
    }

    volatile float waterTint = 1f;
    /** Background tint (gear menu > Background tint): hue in degrees, strength (1 = the original Caribbean blue
     *  look, 0 = none), brightness (1 = unchanged). Defaults reproduce the original tint. */
    volatile float tintHue = DEF_TINT_HUE, tintStrength = 1f, tintBright = 1f;
    static final float DEF_TINT_HUE = 191f;

    static float[] tintRgb(float hue) {
        int c = android.graphics.Color.HSVToColor(new float[]{((hue % 360) + 360) % 360, 1f, 1f});
        return new float[]{((c >> 16) & 255) / 255f, ((c >> 8) & 255) / 255f, (c & 255) / 255f};
    }

    /** mul = mix(1, hue colour, 0.14 * strength), add = hue colour * 0.034 * strength (= the old fixed tint at
     *  hue 191, strength 1). The sea gets the same tint divided by the default one, so it's untouched at defaults. */
    void tintUniforms(int p) {
        float[] c = tintRgb(tintHue), d = tintRgb(DEF_TINT_HUE);
        float k = 0.14f * tintStrength, ka = 0.034f * tintStrength;
        float[] mul = new float[3], add = new float[3], smul = new float[3], sadd = new float[3];
        for (int i = 0; i < 3; i++) {
            mul[i] = 1 + (c[i] - 1) * k; add[i] = c[i] * ka;
            float dm = 1 + (d[i] - 1) * 0.14f, da = d[i] * 0.034f;
            smul[i] = mul[i] / dm; sadd[i] = add[i] - da * smul[i];
        }
        GLES30.glUniform3f(U(p, "uTintMul"), mul[0], mul[1], mul[2]);
        GLES30.glUniform3f(U(p, "uTintAdd"), add[0], add[1], add[2]);
        GLES30.glUniform3f(U(p, "uSeaMul"), smul[0], smul[1], smul[2]);
        GLES30.glUniform3f(U(p, "uSeaAdd"), sadd[0], sadd[1], sadd[2]);
        GLES30.glUniform1f(U(p, "uBright"), tintBright);
        float[] g = glowRgb(tintHue, tintStrength);
        GLES30.glUniform3f(U(p, "uGlowCol"), g[0], g[1], g[2]);
    }

    /** Bevel glow colour from the tint: hue follows it, saturation follows strength (0 = white glow).
     *  At the defaults this is exactly the original cyan (0.35, 0.92, 1.0): hue 187.4, saturation 0.65. */
    static float[] glowRgb(float hue, float strength) {
        float h = hue + (187.38f - DEF_TINT_HUE), s = Math.max(0, Math.min(1, 0.65f * strength));
        int c = android.graphics.Color.HSVToColor(new float[]{((h % 360) + 360) % 360, s, 1f});
        return new float[]{((c >> 16) & 255) / 255f, ((c >> 8) & 255) / 255f, (c & 255) / 255f};
    }

    // ---------------------------------------------------------------- spatial sound
    // Horizon OS already places the panel's audio at the WINDOW (no documented opt-out), so a sound here only
    // adds its offset from the window's centre, as heard from the tracked head: left/right from the difference
    // in azimuth (sin, along the head's ear-to-ear axis) between the sound's spot and the panel centre, and a
    // gentle level change for being nearer/farther than the centre. Never the panel's own direction twice.
    final float[] headR = {1, 0, 0}, headU = {0, 1, 0};
    volatile boolean spatialOn = true;   // --ez spatial false = the old fixed pan by x across the panel
    volatile float spatialK = 1.3f;      // --ef spatial_k F: how strongly the offset pans

    /** Window-space spot (metres; glass at z = 0) -> {azimuth offset (rad, + = right), gain, elevation offset (rad, + = up)}. */
    float[] spatial(float x, float y, float z) {
        if (!spatialOn) return new float[]{x / Math.max(0.1f, lastW) * 0.6f, 1, 0};
        float sx = x - ce[0], sy = y - ce[1], sz = z - ce[2];
        float cx = -ce[0], cy = -ce[1], cz = -ce[2];
        float ds = (float) Math.sqrt(sx * sx + sy * sy + sz * sz) + 1e-4f, dc = (float) Math.sqrt(cx * cx + cy * cy + cz * cz) + 1e-4f;
        float az = asin((sx * headR[0] + sy * headR[1] + sz * headR[2]) / ds) - asin((cx * headR[0] + cy * headR[1] + cz * headR[2]) / dc);
        float el = asin((sx * headU[0] + sy * headU[1] + sz * headU[2]) / ds) - asin((cx * headU[0] + cy * headU[1] + cz * headU[2]) / dc);
        float gain = Math.max(0.7f, Math.min(1.4f, dc / ds));
        return new float[]{az * spatialK, gain, el * spatialK};
    }

    static float asin(float v) { return (float) Math.asin(Math.max(-1, Math.min(1, v)));
    }
    volatile boolean wetFx = true, fishOn = true, galaxyOn = true;   // gear menu
    int wetRun = 0, wetSkipSub = 0;   // debug: tile draws running the bead shader / wet but skipped (fully under water)   // beads running off surfacing tiles (--ez wet false)
    volatile float tapStrength = 2.0f, tapScale = 1.7f;   // ripple from touching the water (tune: --ef tap_amp F --ef tap_scale F)
    volatile float chrome = 1f;   // trophy chrome on the tiles (tune: --ef chrome F, 0 = off)
    volatile float camAmp = 0.5f, bevelGlow = 1f;   // tune: --ef amp F --ef glow F   // Caribbean tint strength (tune: --ef tint F)

    static final float CAM_ZOOM = 0.750f;   // Jazzy's tuned value in Stereo Window

    /** Debug: read back the whole double-width buffer to files/shot.png. */
    void saveShot() {
        ByteBuffer px = ByteBuffer.allocateDirect(bw * bh * 4).order(ByteOrder.nativeOrder());
        GLES30.glViewport(0, 0, bw, bh);
        GLES30.glReadPixels(0, 0, bw, bh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px);
        Bitmap bm = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        bm.copyPixelsFromBuffer(px);
        android.graphics.Matrix flip = new android.graphics.Matrix();
        flip.preScale(1, -1);
        Bitmap out = Bitmap.createBitmap(bm, 0, 0, bw, bh, flip, false);
        try (java.io.FileOutputStream fo = new java.io.FileOutputStream(new java.io.File(act.getFilesDir(), "shot.png"))) {
            out.compress(Bitmap.CompressFormat.PNG, 100, fo);
            Log.i(TAG, "SHOT saved " + bw + "x" + bh);
        } catch (Exception e) { Log.e(TAG, "SHOT failed", e); }
    }
}
