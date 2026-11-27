package com.jazzy.tidepool;

/**
 * Turns raw headset IMU samples into an energy-expenditure estimate.
 *
 * Pure Java (no Android imports) so it can be tested off-device.
 *
 * Method (heuristic, needs real-world calibration):
 *  1. Decimate the ~800 Hz IMU stream to ~50 Hz by averaging into 20 ms bins
 *     (high-frequency jolts would otherwise inflate the signal).
 *  2. ENMO = max(0, |a| - g_ref), where g_ref is a slow running average of |a|.
 *     This is the standard "Euclidean norm minus one g" used for body-worn
 *     accelerometers. The slow g_ref also cancels the sensor's static bias.
 *  3. Average ENMO over each 1 s epoch (milli-g), then map to METs with a piecewise-
 *     linear curve anchored on published hip-worn ENMO cut-points (Hildebrand et al. 2014:
 *     ~69 mg = 3 MET, ~259 mg = 6 MET), with 1.3 MET for standing still.
 *     The head moves with the trunk, so hip cut-points are a reasonable first guess.
 *  4. kcal/min = MET * 3.5 * weightKg / 200.
 *
 * It also reports "gyro jitter" per epoch: the RMS deviation of the 50 Hz angular rate from
 * its 1 s mean (rad/s). A head always wobbles a little (pulse, breathing, posture); a headset
 * lying on a desk only shows sensor noise. {@link WearDetector} uses it.
 *
 * Head motion stats per epoch (rough, uncalibrated):
 *  - turn: total angle the head rotated (integral of |gyro - bias|, with a 3 deg/s deadband so
 *    pulse and breathing don't add up). The gyro bias is learned whenever the headset is still.
 *  - travel: metres the head moved. Gravity is tracked as a vector (rotated by the gyro, slowly
 *    pulled toward the accelerometer), subtracted to get linear acceleration, which is integrated
 *    into a leaky velocity (tau 1 s, so drift can't build up) and then into distance above a
 *    5 cm/s deadband. Good for bobbing, dodging, dancing; under-counts long steady walks.
 */
final class MotionEstimator {
    static final double G = 9.80665;
    private static final long BIN_NS = 20_000_000L;      // 20 ms -> ~50 Hz
    private static final long EPOCH_NS = 1_000_000_000L;  // 1 s
    private static final double GREF_TAU_S = 30.0;        // gravity reference time constant

    /** Piecewise-linear ENMO(mg) -> MET anchor points; extrapolates with last slope, capped. */
    private static final double[][] MET_CURVE = { {0, 1.3}, {69, 3.0}, {259, 6.0} };
    static final double MET_CAP = 12.0;

    private static final double TURN_DEADBAND = Math.toRadians(3);  // rad/s
    private static final double GRAV_TAU_S = 2.0;
    private static final double VEL_TAU_S = 1.0;
    private static final double VEL_DEADBAND = 0.05;                 // m/s

    interface EpochListener {
        /** turnDeg / travelM: how far the head rotated / moved during this epoch. */
        void onEpoch(double enmoMg, double met, double gyroJitter, double turnDeg, double travelM);
    }

    private final EpochListener listener;

    // bin accumulation
    private long binStart = -1;
    private double bx, by, bz, gx, gy, gz;
    private int bn;

    // epoch accumulation
    private long epochStart = -1;
    private double epochEnmoSum;
    private double sgx, sgy, sgz, sgx2, sgy2, sgz2;
    private int epochN;

    private double gRef = G;
    private boolean gRefInit;

    // head motion
    private long lastBinT = -1;
    private double bwx, bwy, bwz;          // gyro bias, rad/s
    private boolean biasInit;
    private double gvx, gvy, gvz;          // gravity vector in sensor frame, m/s^2
    private double vx, vy, vz;             // leaky linear velocity, m/s
    private double epochTurn, epochTravel;

    MotionEstimator(EpochListener listener) { this.listener = listener; }

    /** Feed one sample: accelerometer (m/s^2) and gyro (rad/s), timestamp in nanoseconds. */
    void addSample(long tNs, double ax, double ay, double az, double wx, double wy, double wz) {
        if (binStart < 0) binStart = tNs;
        if (tNs - binStart >= BIN_NS && bn > 0) {
            flushBin(binStart + BIN_NS / 2);
            binStart = tNs;
        }
        bx += ax; by += ay; bz += az;
        gx += wx; gy += wy; gz += wz;
        bn++;
    }

    private void flushBin(long tNs) {
        double x = bx / bn, y = by / bn, z = bz / bn;
        double wx = gx / bn, wy = gy / bn, wz = gz / bn;
        bx = by = bz = gx = gy = gz = 0; bn = 0;
        double mag = Math.sqrt(x * x + y * y + z * z);
        if (!gRefInit) { gRef = mag; gRefInit = true; }
        double alpha = (BIN_NS / 1e9) / GREF_TAU_S;
        gRef += alpha * (mag - gRef);
        double enmoMg = Math.max(0, mag - gRef) / G * 1000.0;
        headMotion(tNs, x, y, z, wx, wy, wz);

        if (epochStart < 0) epochStart = tNs;
        epochEnmoSum += enmoMg;
        sgx += wx; sgy += wy; sgz += wz;
        sgx2 += wx * wx; sgy2 += wy * wy; sgz2 += wz * wz;
        epochN++;
        if (tNs - epochStart >= EPOCH_NS) {
            int n = epochN;
            double mean = epochEnmoSum / n;
            double var = (sgx2 - sgx * sgx / n) + (sgy2 - sgy * sgy / n) + (sgz2 - sgz * sgz / n);
            double jitter = Math.sqrt(Math.max(0, var / n));
            // Still headset: its mean angular rate is the gyro bias.
            if (jitter < 0.005 && mean < 1.0) {
                double k = biasInit ? 0.2 : 1.0;
                bwx += k * (sgx / n - bwx); bwy += k * (sgy / n - bwy); bwz += k * (sgz / n - bwz);
                biasInit = true;
            }
            double turn = Math.toDegrees(epochTurn), travel = epochTravel;
            epochEnmoSum = 0; sgx = sgy = sgz = sgx2 = sgy2 = sgz2 = 0; epochN = 0; epochStart = tNs;
            epochTurn = epochTravel = 0;
            listener.onEpoch(mean, metFor(mean), jitter, turn, travel);
        }
    }

    private void headMotion(long tNs, double ax, double ay, double az, double wx, double wy, double wz) {
        if (lastBinT < 0) { lastBinT = tNs; gvx = ax; gvy = ay; gvz = az; return; }
        double dt = (tNs - lastBinT) / 1e9;
        lastBinT = tNs;
        if (dt <= 0 || dt > 0.2) { vx = vy = vz = 0; return; }  // gap in the data: start over
        wx -= bwx; wy -= bwy; wz -= bwz;
        double w = Math.sqrt(wx * wx + wy * wy + wz * wz);
        if (w > TURN_DEADBAND) epochTurn += w * dt;
        // Rotate the gravity estimate with the head (dg/dt = -w x g), then pull it toward the accelerometer.
        double cx = wy * gvz - wz * gvy, cy = wz * gvx - wx * gvz, cz = wx * gvy - wy * gvx;
        gvx -= cx * dt; gvy -= cy * dt; gvz -= cz * dt;
        double a = dt / GRAV_TAU_S;
        gvx += a * (ax - gvx); gvy += a * (ay - gvy); gvz += a * (az - gvz);
        double lx = ax - gvx, ly = ay - gvy, lz = az - gvz;
        double leak = 1 - dt / VEL_TAU_S;
        vx = vx * leak + lx * dt; vy = vy * leak + ly * dt; vz = vz * leak + lz * dt;
        double v = Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (v > VEL_DEADBAND) epochTravel += v * dt;
    }

    static double metFor(double enmoMg) {
        double[][] c = MET_CURVE;
        if (enmoMg <= c[0][0]) return c[0][1];
        for (int i = 1; i < c.length; i++) {
            if (enmoMg <= c[i][0]) {
                double f = (enmoMg - c[i - 1][0]) / (c[i][0] - c[i - 1][0]);
                return c[i - 1][1] + f * (c[i][1] - c[i - 1][1]);
            }
        }
        int n = c.length;
        double slope = (c[n - 1][1] - c[n - 2][1]) / (c[n - 1][0] - c[n - 2][0]);
        return Math.min(MET_CAP, c[n - 1][1] + slope * (enmoMg - c[n - 1][0]));
    }

    static double kcalPerSecond(double met, double weightKg) {
        return met * 3.5 * weightKg / 200.0 / 60.0;
    }
}
