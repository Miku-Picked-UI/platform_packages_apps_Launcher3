/*
 * Based on iOneUi by Orvex Studio (https://t.me/Orvex_Studio), licensed under GPL-3.0.
 * Copyright (C) 2026 Orvex Studio
 * Copyright (C) 2026 Miku-Picked UI
 *
 * Portions derived from CherryPick Icons (CPI-Kostubet-Edition) by Kostubet and its
 * contributors (https://github.com/Kostubet/CPI-Kostubet-Edition) and ba31k's v1.5.2
 * Genie row-spring model, licensed under GPL-3.0.
 */

package com.android.launcher3.picked;

/**
 * Exact 1:1 port of ba31k's v1.5.2 {@code Ba31kGenieMotion} 3-row spring model:
 * top, center, and bottom rows advance with icon-row-weighted spring responses, creating
 * organic trapezoid funnel pinching and horizontal sway toward the launching/closing icon.
 */
public final class Ba31kGenieMotion {
    private final Spring mBounds = new Spring();
    private final Spring[] mRows = new Spring[] { new Spring(), new Spring(), new Spring() };
    private long mLastTime = Long.MIN_VALUE;
    private double mNominalDirection = 0.0;
    private double mDestination = 0.0;
    private double mFurthest = 0.0;

    public synchronized void reset() {
        mLastTime = Long.MIN_VALUE;
        mNominalDirection = 0.0;
        mDestination = 0.0;
        mFurthest = 0.0;
        mBounds.reset(0.0);
        for (Spring s : mRows) {
            s.reset(0.0);
        }
    }

    public synchronized AppWindowDeformation sample(
            double openFraction,
            double iconLeft,
            double iconWidth,
            double iconRow,
            double strength,
            double response,
            double damping,
            double initialVelocity,
            boolean opening,
            long now) {
        if (!Double.isFinite(openFraction)
                || !Double.isFinite(iconLeft)
                || !Double.isFinite(iconWidth)
                || !Double.isFinite(iconRow)
                || strength <= 0.0) {
            return null;
        }
        double minimized = 1.0 - clamp(openFraction, 0.0, 1.0);
        double elapsed = (mLastTime == Long.MIN_VALUE)
                ? Double.POSITIVE_INFINITY
                : ((now - mLastTime) * 1e-9);
        if (elapsed < 0.0) {
            return null;
        }
        boolean fresh = elapsed > 0.25;
        mLastTime = now;
        double nominal = opening ? 0.0 : 1.0;
        if (fresh || nominal != mNominalDirection) {
            mNominalDirection = nominal;
            mDestination = nominal;
            mFurthest = minimized;
        } else {
            double direction = (mDestination == 0.0) ? -1.0 : 1.0;
            if ((minimized - mFurthest) * direction >= 0.0) {
                mFurthest = minimized;
            } else if (Math.abs(minimized - mFurthest) > 0.025
                    && minimized >= 0.02
                    && minimized <= 0.98) {
                mDestination = 1.0 - mDestination;
                mFurthest = minimized;
            }
        }
        if (fresh) {
            double start = (Math.abs(minimized - mDestination) < 0.002)
                    ? mDestination
                    : (1.0 - mDestination);
            mBounds.reset(start);
            for (Spring spring : mRows) {
                spring.reset(start);
                spring.velocity = (mDestination - start) * (initialVelocity - 1.0) / response;
            }
        }

        double dt = fresh ? (1.0 / 120.0) : Math.min(elapsed, 0.05);
        double direction = (mDestination == 0.0) ? -1.0 : 1.0;
        boolean cropTrails = (minimized - mBounds.position) * direction < -0.018
                && mBounds.velocity * direction >= -0.001
                && Math.abs(minimized - mDestination) >= 0.001;
        double step = followCrop(minimized, direction, response, damping, dt, fresh);
        mBounds.advance(mDestination, response, damping, step);
        if (cropTrails) {
            mBounds.position = minimized;
        }
        double y = clamp(iconRow, -1.0, 1.0);
        // Guarantee a crisp, unmistakable Genie trapezoid funnel for every icon row (including
        // middle-row icons) while preserving the icon's vertical direction.
        double sign = (y < 0.0) ? -1.0 : 1.0;
        double mag = Math.max(0.58, Math.abs(y));
        double bias = (sign < 0.0) ? (-0.82 * mag) : mag;
        for (int index = 0; index < mRows.length; index++) {
            Spring spring = mRows[index];
            double row = index * 0.5;
            double weight = (bias >= 0.0) ? Math.sqrt(row) : (1.0 - Math.sqrt(1.0 - row));
            double ratio = 1.0 + 0.5 * direction * bias * (1.0 - 2.0 * weight);
            spring.advance(mDestination, response * ratio, damping, step);
        }

        double openFractionNow = 1.0 - minimized;
        double calibration = 0.86 - 0.42 * ease((openFractionNow - 0.34) / 0.55);
        double gain = strength
                * calibration
                * ease(minimized / 0.035)
                * ease(openFractionNow / 0.06);
        if (gain == 0.0) {
            return null;
        }

        double b = clamp(mBounds.position, 0.0, 1.0);
        double minScale = clamp(iconWidth / 0.4, 0.05, 0.95);
        double counterScale = (1.0 - b + minScale * b) / (1.0 - b + 0.4 * minScale * b);
        double anchor = (clamp(iconLeft, 0.0, 1.0) - 0.5) * 0.6;
        double center = mRows[1].position;
        double top = mRows[0].position;
        double bottom = mRows[2].position;
        double topInset = clamp(gain * 0.3 * counterScale * (top - b), -0.22, 0.22);
        double bottomInset = clamp(gain * 0.3 * counterScale * (bottom - b), -0.22, 0.22);
        double centerShift = (center - b) * anchor;
        double topShift = clamp(
                gain * (centerShift + counterScale * (top - center) * anchor), -0.26, 0.26);
        double bottomShift = clamp(
                gain * (centerShift + counterScale * (bottom - center) * anchor), -0.26, 0.26);
        double maxAbs = Math.max(
                Math.max(Math.abs(topInset), Math.abs(bottomInset)),
                Math.max(Math.abs(topShift), Math.abs(bottomShift)));
        if (maxAbs < 0.0002) {
            return null;
        }
        return new AppWindowDeformation(
                (float) topInset,
                (float) -bottomInset,
                (float) Math.max(0.52, 1.0 - 2.0 * topInset),
                (float) Math.max(0.52, 1.0 - 2.0 * bottomInset),
                (float) (0.5 + topShift),
                (float) (0.5 + bottomShift));
    }

    private double followCrop(
            double measured,
            double direction,
            double response,
            double damping,
            double dt,
            boolean fresh) {
        if (Math.abs(measured - mDestination) < 0.001 || mBounds.velocity * direction < -0.001) {
            return dt;
        }
        double distance = (measured - mBounds.position) * direction;
        if (distance <= 0.0) {
            return (distance > -0.018) ? 0.0 : dt;
        }
        double low = 0.0;
        double high = fresh ? (3.0 * response) : Math.max(2.0 * response, 4.0 * dt);
        if ((mBounds.evaluate(mDestination, response, damping, high) - measured) * direction < 0.0) {
            return dt;
        }
        for (int i = 0; i < 14; i++) {
            double at = (low + high) * 0.5;
            if ((mBounds.evaluate(mDestination, response, damping, at) - measured) * direction < 0.0) {
                low = at;
            } else {
                high = at;
            }
        }
        return (low + high) * 0.5;
    }

    public static double ease(double value) {
        double t = clamp(value, 0.0, 1.0);
        return t * t * (3.0 - 2.0 * t);
    }

    public static float droplet(double fraction, boolean opening, double strength) {
        double phase = opening ? fraction : (1.0 - fraction);
        double hold = opening ? 0.12 : 0.17;
        return (float) (strength * ease(phase / 0.06) * (1.0 - ease((phase - hold) / 0.40)));
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static final class Spring {
        double position = 0.0;
        double velocity = 0.0;
        private double evaluatedVelocity = 0.0;

        void reset(double value) {
            position = value;
            velocity = 0.0;
        }

        double evaluate(double target, double response, double damping, double seconds) {
            double omega = (2.0 * Math.PI) / response;
            double displacement = position - target;
            double decayRate = omega * damping;
            if (damping > 1.0) {
                double root = omega * Math.sqrt(damping * damping - 1.0);
                double slow = root - decayRate;
                double fast = -root - decayRate;
                double slowStart = (velocity - fast * displacement) / (slow - fast);
                double a = slowStart * Math.exp(slow * seconds);
                double b = (displacement - slowStart) * Math.exp(fast * seconds);
                evaluatedVelocity = slow * a + fast * b;
                return target + a + b;
            }
            double decay = Math.exp(-decayRate * seconds);
            double impulse = velocity + decayRate * displacement;
            double rate = omega * Math.sqrt(1.0 - damping * damping);
            double sine = (rate < 1e-6) ? seconds : (Math.sin(rate * seconds) / rate);
            double cosine = Math.cos(rate * seconds);
            double next = displacement * cosine + impulse * sine;
            evaluatedVelocity =
                    (impulse * cosine - displacement * rate * rate * sine - decayRate * next)
                            * decay;
            return target + next * decay;
        }

        void advance(double target, double response, double damping, double seconds) {
            position = evaluate(target, response, damping, seconds);
            velocity = evaluatedVelocity;
        }
    }
}
