package com.jazzy.tidepool;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.util.Log;

import java.util.Random;

/**
 * Water sounds: a recorded plop when you touch the water (two takes, picked at random), a bigger splash
 * when a tile dives in to launch, soft bubbles / drips as rows sink into / rise out of the water while
 * scrolling. Recordings are CC0 from OpenGameArt (see licenses/SOUNDS.md).
 * Panned to where it happened; playback rate varied slightly so repeats don't sound identical.
 */
class Sounds {
    final SoundPool pool;
    final int[] plops = new int[2];
    int diveId = 0;
    final int[] sinks = new int[1], rises = new int[2];
    long lastSink = 0, lastRise = 0;
    volatile float rowVolume = 0.35f;   // tune: --ef row_sound F (rows sinking/rising while scrolling)
    final java.util.Set<Integer> ready = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    final Random rnd = new Random();
    volatile float volume = 0.7f;   // tune: --ef sound F (0 = silent)

    Sounds(Context ctx) {
        pool = new SoundPool.Builder().setMaxStreams(6).setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build();
        pool.setOnLoadCompleteListener((p, id, status) -> {
            if (status == 0) ready.add(id); else Log.w(LauncherActivity.TAG, "sound load failed " + id);
        });
        try {
            plops[0] = pool.load(ctx.getAssets().openFd("sounds/plop1.ogg"), 1);
            plops[1] = pool.load(ctx.getAssets().openFd("sounds/plop2.ogg"), 1);
            diveId = pool.load(ctx.getAssets().openFd("sounds/dive.ogg"), 1);
            sinks[0] = pool.load(ctx.getAssets().openFd("sounds/sink.ogg"), 1);   // one single ploop (Jazzy dropped the multi-ploop)
            for (int k = 0; k < 2; k++) rises[k] = pool.load(ctx.getAssets().openFd("sounds/rise" + (k + 1) + ".ogg"), 1);
        } catch (Exception e) { Log.w(LauncherActivity.TAG, "sounds", e); }
    }

    /** pan = 0 (left) .. 1 (right), gain from Pool.spatial(). */
    void plop(float pan, float gain) {
        play(plops[rnd.nextInt(plops.length)], pan, 0.8f * gain, 0.92f + rnd.nextFloat() * 0.16f, "plop");
    }

    void dive(float pan, float gain) { play(diveId, pan, 0.8f * gain, 0.95f + rnd.nextFloat() * 0.1f, "dive"); }

    /** A row of tiles went into (down) or came out of the water while scrolling. speed01 = how fast, 0..1.
     *  Quiet; at most one of each kind every 90 ms so a fast spin doesn't rattle. */
    void row(boolean down, float[] sp, float speed01) {
        float fx = sp[0];
        long now = android.os.SystemClock.uptimeMillis();
        if (down) { if (now - lastSink < 90) return; lastSink = now; }
        else { if (now - lastRise < 90) return; lastRise = now; }
        int[] set = down ? sinks : rises;
        float g = rowVolume / Math.max(1e-3f, volume) * (0.6f + 0.4f * speed01) * sp[1];   // play() multiplies by volume
        play(set[rnd.nextInt(set.length)], fx, g * (volume > 0 ? 1 : 0), 0.9f + rnd.nextFloat() * 0.2f, down ? "sink" : "rise");
    }

    void play(int id, float fx, float gain, float rate, String what) {
        if (id == 0 || !ready.contains(id) || volume <= 0) return;
        float p = Math.max(0, Math.min(1, fx)) * (float) Math.PI / 2;          // equal-power pan
        float l = (float) Math.cos(p) * 1.414f, r = (float) Math.sin(p) * 1.414f;
        float v = volume * gain;
        int s = pool.play(id, Math.min(1, v * l), Math.min(1, v * r), 1, 0, rate);
        Log.i(LauncherActivity.TAG, String.format("SOUND %s stream %d pan %.2f L %.2f R %.2f", what, s, fx, Math.min(1, v * l), Math.min(1, v * r)));
    }

    void release() { pool.release(); }
}
