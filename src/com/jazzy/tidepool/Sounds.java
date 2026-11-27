package com.jazzy.tidepool;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;

/**
 * Soft water sounds, synthesised at start-up (no audio assets): a "plop" when you touch the water and a
 * deeper "bloop" + a few trailing bubbles when a tile dives in to launch. A water drop sounds like a
 * little air bubble ringing with a RISING pitch, so each sound is a few such pure-sine bubbles with a
 * soft attack and a round low body. Panned to where it happened, pitch varied slightly each time.
 */
class Sounds {
    static final int SR = 44100;
    final SoundPool pool;
    int plopId = 0, diveId = 0;
    volatile boolean plopOk = false, diveOk = false;
    final Random rnd = new Random();
    volatile float volume = 0.7f;   // tune: --ef sound F (0 = silent)

    Sounds(Context ctx) {
        pool = new SoundPool.Builder().setMaxStreams(6).setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build();
        pool.setOnLoadCompleteListener((p, id, status) -> {
            if (status != 0) { Log.w(LauncherActivity.TAG, "sound load failed " + id); return; }
            if (id == plopId) plopOk = true;
            if (id == diveId) diveOk = true;
        });
        try {
            plopId = pool.load(wav(ctx, "plop.wav", plop()), 1);
            diveId = pool.load(wav(ctx, "dive.wav", dive()), 1);
        } catch (Exception e) { Log.w(LauncherActivity.TAG, "sounds", e); }
    }

    /** fx = 0 (left edge) .. 1 (right edge) of the panel. */
    void plop(float fx, float strength) { play(plopId, plopOk, fx, 0.75f * strength, 0.9f + rnd.nextFloat() * 0.2f); }
    void dive(float fx) { play(diveId, diveOk, fx, 1f, 0.94f + rnd.nextFloat() * 0.12f); }

    void play(int id, boolean ok, float fx, float gain, float rate) {
        if (!ok || volume <= 0) return;
        float p = Math.max(0, Math.min(1, fx)) * (float) Math.PI / 2;          // equal-power pan
        float l = (float) Math.cos(p) * 1.414f, r = (float) Math.sin(p) * 1.414f;
        float v = volume * gain;
        int s = pool.play(id, Math.min(1, v * l), Math.min(1, v * r), 1, 0, rate);
        Log.i(LauncherActivity.TAG, "SOUND " + (id == plopId ? "plop" : "dive") + " stream " + s);
    }

    void release() { pool.release(); }

    // ---------------------------------------------------------------- synthesis
    /** One ringing bubble added into buf: pitch glides f0 -> f1 (time constant sweep), decays over `decay` s. */
    static void bubble(float[] buf, float at, float f0, float f1, float sweep, float decay, float gain) {
        int i0 = (int) (at * SR);
        double ph = 0;
        for (int i = i0; i < buf.length; i++) {
            float t = (i - i0) / (float) SR;
            float env = (1 - (float) Math.exp(-t / 0.003f)) * (float) Math.exp(-t / decay);
            if (env < 1e-4f && t > 0.01f) break;
            double f = f0 + (f1 - f0) * (1 - Math.exp(-t / sweep));
            ph += 2 * Math.PI * f / SR;
            buf[i] += gain * env * (float) (Math.sin(ph) + 0.12 * Math.sin(2 * ph));
        }
    }

    /** A soft low body under the bubble (makes it round instead of beepy). */
    static void body(float[] buf, float at, float f, float decay, float gain) { bubble(buf, at, f, f * 0.8f, 0.05f, decay, gain); }

    static float[] plop() {
        float[] b = new float[(int) (SR * 0.6f)];
        bubble(b, 0, 380, 880, 0.035f, 0.075f, 0.8f);
        body(b, 0, 150, 0.045f, 0.3f);
        bubble(b, 0.105f, 720, 1250, 0.02f, 0.035f, 0.15f);   // a tiny second bubble
        return b;
    }

    static float[] dive() {
        float[] b = new float[SR];
        bubble(b, 0, 210, 520, 0.05f, 0.14f, 0.9f);
        body(b, 0, 85, 0.09f, 0.4f);
        Random r = new Random(11);
        float[] at = {0.17f, 0.26f, 0.35f, 0.47f, 0.6f}, g = {0.22f, 0.16f, 0.13f, 0.09f, 0.06f};
        for (int k = 0; k < at.length; k++) {
            float f = 520 + r.nextFloat() * 420;
            bubble(b, at[k], f, f * 1.8f, 0.02f, 0.03f + r.nextFloat() * 0.015f, g[k]);
        }
        return b;
    }

    /** Normalise, fade the end, and write a 16-bit mono WAV into the app's cache. */
    static String wav(Context ctx, String name, float[] s) throws Exception {
        float peak = 1e-6f;
        for (float v : s) peak = Math.max(peak, Math.abs(v));
        int n = s.length, fade = SR / 20;
        ByteBuffer bb = ByteBuffer.allocate(44 + n * 2).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("RIFF".getBytes()).putInt(36 + n * 2).put("WAVE".getBytes()).put("fmt ".getBytes())
          .putInt(16).putShort((short) 1).putShort((short) 1).putInt(SR).putInt(SR * 2).putShort((short) 2).putShort((short) 16)
          .put("data".getBytes()).putInt(n * 2);
        for (int i = 0; i < n; i++) {
            float v = s[i] / peak * 0.7f * Math.min(1, (n - i) / (float) fade);
            bb.putShort((short) Math.round(v * 32767));
        }
        File f = new File(ctx.getCacheDir(), name);
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(bb.array()); }
        return f.getAbsolutePath();
    }
}
