package com.jazzy.tidepool;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Random;

/**
 * Water sounds with our own little binaural mixer (one low-latency stereo AudioTrack).
 * Recorded CC0 sounds (licenses/SOUNDS.md): a plop when you touch the water, a splash when a tile dives in
 * to launch, a ploop / drips as rows sink into / rise out of the water while scrolling.
 *
 * Horizon OS already places the panel's audio at the window, so each sound only carries its OFFSET from the
 * panel centre as heard from the tracked head (Pool.spatial): azimuth az and elevation el, radians.
 *  - left/right: interaural time difference (Woodworth: a/c (th + sin th), up to ~0.65 ms) + level
 *    difference + head shadow (the far ear a bit duller);
 *  - up/down: the pinna cues our ears use for height: a spectral notch that rises with elevation
 *    (~6 kHz below .. ~10 kHz above), a brightness tilt (high shelf), and a tiny pitch lift.
 */
class Sounds {
    static final int SR = 48000, BLOCK = 240;   // 5 ms blocks
    static final float HEAD_A = 0.0875f, C_SOUND = 343f;

    static class Clip { float[] s; String name; }
    final Clip[] plops = new Clip[2], rises = new Clip[2];
    Clip dive, sink;

    /** One playing sound: per-ear read offsets (ITD), gains, and two biquads + a one-pole per ear. */
    static class Voice {
        Clip c; double pos, step; double dL, dR;   // delays in source samples
        float gL, gR;
        final Biquad[] nL = {new Biquad(), new Biquad()}, nR = {new Biquad(), new Biquad()};
        float lpL = 1, lpR = 1, zL, zR;            // head shadow one-pole (coefficient, state)
    }

    /** RBJ cookbook biquad (direct form 1). */
    static class Biquad {
        float b0 = 1, b1, b2, a1, a2, x1, x2, y1, y2;
        float run(float x) {
            float y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x; y2 = y1; y1 = y; return y;
        }
        void peak(double f, double q, double dB) {
            double A = Math.pow(10, dB / 40), w = 2 * Math.PI * f / SR, al = Math.sin(w) / (2 * q), cs = Math.cos(w);
            set(1 + al * A, -2 * cs, 1 - al * A, 1 + al / A, -2 * cs, 1 - al / A);
        }
        void highShelf(double f, double dB) {
            double A = Math.pow(10, dB / 40), w = 2 * Math.PI * f / SR, cs = Math.cos(w), al = Math.sin(w) / 2 * Math.sqrt(2);
            double sA = 2 * Math.sqrt(A) * al;
            set(A * ((A + 1) + (A - 1) * cs + sA), -2 * A * ((A - 1) + (A + 1) * cs), A * ((A + 1) + (A - 1) * cs - sA),
                (A + 1) - (A - 1) * cs + sA, 2 * ((A - 1) - (A + 1) * cs), (A + 1) - (A - 1) * cs - sA);
        }
        void set(double B0, double B1, double B2, double A0, double A1, double A2) {
            b0 = (float) (B0 / A0); b1 = (float) (B1 / A0); b2 = (float) (B2 / A0); a1 = (float) (A1 / A0); a2 = (float) (A2 / A0);
        }
    }

    final ArrayList<Voice> voices = new ArrayList<>();
    final Random rnd = new Random();
    volatile float volume = 0.5f;      // tune: --ef sound F (0 = silent); was 0.7 (Jazzy: a bit quieter)
    volatile float rowVolume = 0.08f;  // tune: --ef row_sound F; was 0.35, then 0.25 (-10 dB more, Jazzy)
    volatile float elevK = 2f;         // tune: --ef elev_k F: height cues exaggerated 2x (a panel spans only ~+-20 deg)
    volatile boolean running = true;
    long lastSink = 0, lastRise = 0;
    AudioTrack track;
    Thread thread;
    // debug: record the next N seconds of the mix to files/mix.wav (--ef sound_dump SECONDS)
    volatile float[] dump; int dumpN = 0; final Context ctx;

    Sounds(Context ctx) {
        this.ctx = ctx;
        try {
            plops[0] = load("plop1"); plops[1] = load("plop2"); dive = load("dive"); sink = load("sink");
            rises[0] = load("rise1"); rises[1] = load("rise2");
        } catch (Exception e) { Log.w(LauncherActivity.TAG, "sounds", e); }
        thread = new Thread(this::mixLoop, "TidepoolAudio");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    Clip load(String name) throws Exception {
        try (InputStream in = ctx.getAssets().open("sounds/" + name + ".wav")) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384]; int r;
            while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            byte[] b = bo.toByteArray();
            ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
            int p = 12, dataAt = -1, dataLen = 0;
            while (p + 8 <= b.length) {   // walk the RIFF chunks to "data"
                String id = new String(b, p, 4, "US-ASCII"); int len = bb.getInt(p + 4);
                if (id.equals("data")) { dataAt = p + 8; dataLen = Math.min(len, b.length - p - 8); break; }
                p += 8 + len + (len & 1);
            }
            Clip c = new Clip(); c.name = name;
            c.s = new float[Math.max(0, dataLen / 2)];
            for (int i = 0; i < c.s.length; i++) c.s[i] = bb.getShort(dataAt + i * 2) / 32768f;
            return c;
        }
    }

    // ---------------------------------------------------------------- triggers (any thread)
    /** sp = Pool.spatial(): {azimuth offset, gain, elevation offset} */
    void plop(float[] sp) { play(plops[rnd.nextInt(plops.length)], sp, 0.8f, 0.92f + rnd.nextFloat() * 0.16f, "plop"); }

    void dive(float[] sp) { play(dive, sp, 0.8f, 0.95f + rnd.nextFloat() * 0.1f, "dive"); }

    /** A row of tiles went into (down) or came out of the water while scrolling. speed01 = how fast, 0..1.
     *  Quiet; at most one of each kind every 90 ms so a fast spin doesn't rattle. */
    void row(boolean down, float[] sp, float speed01) {
        long now = android.os.SystemClock.uptimeMillis();
        if (down) { if (now - lastSink < 90) return; lastSink = now; }
        else { if (now - lastRise < 90) return; lastRise = now; }
        Clip c = down ? sink : rises[rnd.nextInt(rises.length)];
        play(c, sp, rowVolume / 0.5f * (0.6f + 0.4f * speed01),   // follows the master volume (0.5 = default)
             0.9f + rnd.nextFloat() * 0.2f, down ? "sink" : "rise");
    }

    void play(Clip c, float[] sp, float gain, float rate, String what) {
        if (c == null || c.s.length == 0 || volume <= 0) return;
        float az = sp[0], el = sp[2] * elevK;
        float th = Math.max(-1.5f, Math.min(1.5f, az));
        float e = Math.max(-1, Math.min(1, el / 0.7f));          // ~ +-40 degrees = full cue
        Voice v = new Voice();
        v.c = c;
        v.step = rate * (1 + 0.035f * e);                         // brighter/higher feels higher
        // ITD: the far ear hears it later
        double itd = HEAD_A / C_SOUND * (Math.abs(th) + Math.sin(Math.abs(th))) * SR * v.step;
        if (th > 0) v.dL = itd; else v.dR = itd;
        // ILD: equal-power-ish pan on sin(az), never fully one-sided
        float p = 0.5f + 0.5f * (float) Math.sin(th) * 0.9f;
        float g = volume * gain * sp[1];
        v.gL = g * (float) Math.cos(p * Math.PI / 2) * 1.414f;
        v.gR = g * (float) Math.sin(p * Math.PI / 2) * 1.414f;
        // head shadow: far ear loses highs (one-pole low-pass, cutoff falls with |az|)
        double fc = 16000 - 11000 * Math.min(1, Math.abs(Math.sin(th)) * 1.4);
        float lp = (float) (1 - Math.exp(-2 * Math.PI * fc / SR));
        if (th > 0) v.lpL = lp; else v.lpR = lp;
        // height: pinna notch rising with elevation + brightness tilt (same for both ears)
        double notchF = 8000 + 2200 * e, notchDb = -4 - 8 * Math.abs(e), shelfDb = 6 * e;
        for (Biquad[] ear : new Biquad[][]{v.nL, v.nR}) { ear[0].peak(notchF, 2.2, notchDb); ear[1].highShelf(4500, shelfDb); }
        synchronized (voices) { if (voices.size() < 12) voices.add(v); voices.notifyAll(); }
        Log.i(LauncherActivity.TAG, String.format("SOUND %s az %.0f el %.0f deg  gL %.2f gR %.2f itd %.2f ms notch %.0f Hz shelf %.1f dB",
                what, Math.toDegrees(az), Math.toDegrees(sp[2]), v.gL, v.gR, itd / SR / v.step * 1000, notchF, shelfDb));
    }

    // ---------------------------------------------------------------- the mixer
    void mixLoop() {
        int min = AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT);
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(SR).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(Math.max(min, BLOCK * 8 * 4))
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .setTransferMode(AudioTrack.MODE_STREAM).build();
        } catch (Exception e) { Log.e(LauncherActivity.TAG, "AudioTrack", e); return; }
        float[] out = new float[BLOCK * 2];
        int idle = 0;
        boolean playing = false;
        while (running) {
            synchronized (voices) {
                while (running && voices.isEmpty() && idle > 200 && dump == null) {   // ~1 s of silence: pause, sleep
                    if (playing) { track.pause(); track.flush(); playing = false; }
                    try { voices.wait(); } catch (InterruptedException ie) { return; }
                    idle = 0;
                }
            }
            if (!running) break;
            if (!playing) { track.play(); playing = true; }
            java.util.Arrays.fill(out, 0);
            boolean any;
            synchronized (voices) {
                any = !voices.isEmpty();
                for (int k = voices.size() - 1; k >= 0; k--) if (!mix(voices.get(k), out)) voices.remove(k);
            }
            idle = any ? 0 : idle + 1;
            for (int i = 0; i < out.length; i++) { float x = out[i]; out[i] = x / (1 + Math.abs(x) * 0.25f); }   // gentle limiter
            float[] d = dump;
            if (d != null) {
                int n = Math.min(out.length, d.length - dumpN);
                System.arraycopy(out, 0, d, dumpN, n); dumpN += n;
                if (dumpN >= d.length) { dump = null; writeDump(d); }
            }
            track.write(out, 0, out.length, AudioTrack.WRITE_BLOCKING);
        }
        track.release();
    }

    static float at(float[] s, double p) {
        if (p < 0) return 0;
        int i = (int) p; if (i + 1 >= s.length) return 0;
        float f = (float) (p - i); return s[i] + (s[i + 1] - s[i]) * f;
    }

    /** Adds one block of a voice into out; false when it's finished. */
    boolean mix(Voice v, float[] out) {
        float[] s = v.c.s;
        for (int i = 0; i < BLOCK; i++) {
            float l = at(s, v.pos - v.dL), r = at(s, v.pos - v.dR);
            l = v.nL[1].run(v.nL[0].run(l)); r = v.nR[1].run(v.nR[0].run(r));
            v.zL += (l - v.zL) * v.lpL; v.zR += (r - v.zR) * v.lpR;
            out[i * 2] += v.zL * v.gL; out[i * 2 + 1] += v.zR * v.gR;
            v.pos += v.step;
        }
        return v.pos - Math.max(v.dL, v.dR) < s.length + 2400;   // + 50 ms for the filters to ring out
    }

    void dumpSeconds(float sec) {
        dumpN = 0; dump = new float[(int) (sec * SR) * 2];
        synchronized (voices) { voices.notifyAll(); }
    }

    void writeDump(float[] d) {
        ByteBuffer bb = ByteBuffer.allocate(44 + d.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("RIFF".getBytes()).putInt(36 + d.length * 2).put("WAVE".getBytes()).put("fmt ".getBytes())
          .putInt(16).putShort((short) 1).putShort((short) 2).putInt(SR).putInt(SR * 4).putShort((short) 4).putShort((short) 16)
          .put("data".getBytes()).putInt(d.length * 2);
        for (float x : d) bb.putShort((short) Math.max(-32767, Math.min(32767, Math.round(x * 32767))));
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(new java.io.File(ctx.getFilesDir(), "mix.wav"))) {
            o.write(bb.array()); Log.i(LauncherActivity.TAG, "SOUND dump written");
        } catch (Exception e) { Log.w(LauncherActivity.TAG, "dump", e); }
    }

    void release() {
        running = false;
        synchronized (voices) { voices.notifyAll(); }
    }
}
