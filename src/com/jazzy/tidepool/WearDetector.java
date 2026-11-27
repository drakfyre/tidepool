package com.jazzy.tidepool;

/**
 * Guesses whether the headset is on a head, from 1 s IMU epochs. Pure Java.
 *
 * Why: with the proximity sensor overridden (or the screen kept awake), a headset left on
 * a desk keeps the display on, and the estimator would count 1.3 MET of "resting" burn
 * forever. Logged data (Nov 2026) shows a desk-bound headset at ~0.1 mg ENMO, while a worn
 * one almost never stays below ~1 mg for a whole minute.
 *
 * Rule: an epoch is "still" when ENMO and gyro jitter are both below their thresholds.
 * After {@link #STILL_LIMIT_S} still epochs in a row the headset counts as off-head, and the
 * caller should take back what it counted during that still run (so it's replaced by 0).
 * The first non-still epoch puts it back on-head (picking it up is clearly movement).
 */
final class WearDetector {
    static final double ENMO_STILL_MG = 0.5;
    /** rad/s. A worn head at rest is well above this; tune with the jitter column in the CSV. */
    static final double GYRO_STILL = 0.0025;
    static final int STILL_LIMIT_S = 60;

    private int stillRun;
    private boolean onHead = true;

    /** Result of one epoch. */
    enum Change { NONE, TOOK_OFF, PUT_ON }

    Change epoch(double enmoMg, double gyroJitter) {
        boolean still = enmoMg < ENMO_STILL_MG && gyroJitter < GYRO_STILL;
        if (!still) {
            stillRun = 0;
            if (!onHead) { onHead = true; return Change.PUT_ON; }
            return Change.NONE;
        }
        stillRun++;
        if (onHead && stillRun >= STILL_LIMIT_S) { onHead = false; return Change.TOOK_OFF; }
        return Change.NONE;
    }

    boolean onHead() { return onHead; }
    /** Consecutive still epochs so far (including this one). */
    int stillRun() { return stillRun; }
}
