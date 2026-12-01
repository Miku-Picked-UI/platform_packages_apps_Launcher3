/*
 * Based on iOneUi by Orvex Studio (https://t.me/Orvex_Studio), licensed under GPL-3.0.
 * Copyright (C) 2026 Orvex Studio
 * Copyright (C) 2026 Miku-Picked UI
 *
 * Portions derived from CherryPick Icons (CPI-Kostubet-Edition) by Kostubet and its
 * contributors (https://github.com/Kostubet/CPI-Kostubet-Edition) and ba31k's iOS 27
 * Genie motion engine, licensed under the GNU General Public License v3.0.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms
 * of the GNU General Public License as published by the Free Software Foundation, either
 * version 3 of the License, or (at your option) any later version.
 */

package com.android.launcher3.picked;

import android.content.Context;
import android.provider.Settings;
import android.view.animation.Interpolator;

/**
 * Native Launcher3 port of iOneUi's physics-based app open &amp; close motion engines:
 * <ul>
 *   <li>Mode 1: ba31k iOS 27 spring (analytical underdamped/overdamped spring + droplet corners + arc)</li>
 *   <li>Mode 2: CPI Genie spring (critically damped spring + droplet corners + arc)</li>
 * </ul>
 * Controlled live via {@code Settings.Secure picked_ios_app_*}.
 */
public final class IosAppMotion {
    public static final int MODE_OFF = 0;
    public static final int MODE_IOS27 = 1;
    public static final int MODE_CPI_GENIE = 2;

    public static final String SETTING_MODE = "picked_ios_app_motion";
    public static final String SETTING_OPEN_SPEED = "picked_ios_app_open_speed";
    public static final String SETTING_CLOSE_SPEED = "picked_ios_app_close_speed";
    public static final String SETTING_DAMPING = "picked_ios_app_damping";
    public static final String SETTING_DROPLET = "picked_ios_app_droplet";
    public static final String SETTING_ARC = "picked_ios_app_arc";

    private static final double OPEN_RESPONSE_BASE = 0.240;
    private static final double CLOSE_RESPONSE_BASE = 0.336;
    private static final double SETTLE_OMEGA_T = 9.23;

    private IosAppMotion() {}

    public static int mode(Context context) {
        if (context == null) return MODE_OFF;
        int m = Settings.Secure.getInt(context.getContentResolver(), SETTING_MODE, MODE_OFF);
        return (m >= MODE_OFF && m <= MODE_CPI_GENIE) ? m : MODE_OFF;
    }

    public static boolean isEnabled(Context context) {
        return mode(context) != MODE_OFF;
    }

    public static boolean isDropletEnabled(Context context) {
        return isEnabled(context)
                && Settings.Secure.getInt(context.getContentResolver(), SETTING_DROPLET, 1) != 0;
    }

    public static boolean isArcEnabled(Context context) {
        return isEnabled(context)
                && Settings.Secure.getInt(context.getContentResolver(), SETTING_ARC, 1) != 0;
    }

    private static double speedScale(Context context, String key) {
        int pct = Settings.Secure.getInt(context.getContentResolver(), key, 100);
        pct = Math.max(50, Math.min(200, pct));
        return pct / 100.0;
    }

    public static double damping(Context context) {
        if (mode(context) == MODE_CPI_GENIE) return 1.0;
        int pct = Settings.Secure.getInt(context.getContentResolver(), SETTING_DAMPING, 88);
        pct = Math.max(50, Math.min(120, pct));
        return pct / 100.0;
    }

    /** Analytical spring interpolator for app open (iOneUi CpiSpringInterpolator). */
    public static SpringCurve openSpring(Context context) {
        double response = OPEN_RESPONSE_BASE / speedScale(context, SETTING_OPEN_SPEED);
        if (mode(context) == MODE_CPI_GENIE) {
            return SpringCurve.forCpiGenie(response);
        }
        return SpringCurve.forBa31k(response, damping(context), 1.0);
    }

    /** Optional curved arc X interpolator (AppGenieTrajectory p^0.68). */
    public static Interpolator arcX(Interpolator spring) {
        return input -> curve(spring.getInterpolation(input), 0.68f);
    }

    /** Optional curved arc Y interpolator (AppGenieTrajectory p^0.52). */
    public static Interpolator arcY(Interpolator spring) {
        return input -> curve(spring.getInterpolation(input), 0.52f);
    }

    /** Closing spring stiffness derived from iOneUi's close response (0.336 s / speed). */
    public static float closeStiffness(Context context) {
        double response = CLOSE_RESPONSE_BASE / speedScale(context, SETTING_CLOSE_SPEED);
        double omega = (2.0 * Math.PI) / Math.max(0.08, response);
        return (float) Math.max(120.0, Math.min(1200.0, omega * omega));
    }

    /** Closing spring damping ratio (0.88 default for iOS 27 bounce, 1.0 for CPI Genie). */
    public static float closeDamping(Context context) {
        return (float) damping(context);
    }

    /**
     * Droplet corner morph from Ba31kGenieMotion.droplet: inflates the window corner radius into
     * a liquid capsule near the icon, then smoothly relaxes.
     */
    public static float dropletRadius(
            float baseRadius, float maxRadius, float progress, boolean opening) {
        double phase = opening ? progress : (1.0 - progress);
        double hold = opening ? 0.12 : 0.17;
        double boost = ease(phase / 0.06) * (1.0 - ease((phase - hold) / 0.40));
        if (boost <= 0.001 || maxRadius <= baseRadius) return baseRadius;
        return (float) (baseRadius + (maxRadius - baseRadius) * boost * 0.85);
    }

    /**
     * Genie horizontal funnel shear toward the launching icon (derived from Ba31kGenieMotion
     * anchor shift): tilts the window toward its icon mid-flight, then settles to 0.
     */
    public static float genieSkewX(float iconCenterX, float screenWidth, float progress) {
        if (screenWidth <= 1f || progress <= 0.005f || progress >= 0.995f) return 0f;
        float anchor = Math.max(-0.5f, Math.min(0.5f, (iconCenterX / screenWidth) - 0.5f));
        double env = ease(progress / 0.12) * (1.0 - ease((progress - 0.15) / 0.65));
        return (float) (-anchor * env * 0.28);
    }

    private static double ease(double value) {
        double t = Math.max(0.0, Math.min(1.0, value));
        return t * t * (3.0 - 2.0 * t);
    }

    private static float curve(float progress, float power) {
        float p = Math.max(0.0f, Math.min(1.0f, progress));
        float join = 0.08f;
        if (p >= join) {
            return (float) Math.pow(p, power);
        }
        float t = p / join;
        float value = (float) Math.pow(join, power);
        return value * ((3.0f - power) * t * t + (power - 2.0f) * t * t * t);
    }

    /** Exact analytical spring curve ported from iOneUi's CpiSpringInterpolator. */
    public static final class SpringCurve implements Interpolator {
        private final double mResponse;
        private final double mDamping;
        private final double mInitialVelocity;
        private final double mDurationSec;
        private final double mEndNormalization;

        private SpringCurve(
                double response, double damping, double initialVelocity, double durationSec) {
            mResponse = Math.max(0.05, response);
            mDamping = Math.max(0.25, damping);
            mInitialVelocity = initialVelocity;
            mDurationSec = Math.max(0.08, durationSec);
            double rawEnd = evaluateRaw(mDurationSec);
            mEndNormalization = (Math.abs(rawEnd) > 1e-6) ? (1.0 / rawEnd) : 1.0;
        }

        public static SpringCurve forCpiGenie(double response) {
            double safeResponse = Math.max(0.05, response);
            double omega = (2.0 * Math.PI) / safeResponse;
            double durationSec = SETTLE_OMEGA_T / omega;
            return new SpringCurve(safeResponse, 1.0, 1.0, durationSec);
        }

        public static SpringCurve forBa31k(
                double response, double damping, double initialVelocity) {
            double safeResponse = Math.max(0.05, response);
            double safeDamping = Math.max(0.35, damping);
            double omega = (2.0 * Math.PI) / safeResponse;
            double decayFactor = Math.min(1.0, safeDamping);
            double durationSec = SETTLE_OMEGA_T / (omega * decayFactor);
            return new SpringCurve(safeResponse, safeDamping, initialVelocity, durationSec);
        }

        public long getDurationMs() {
            return Math.max(120L, Math.round(mDurationSec * 1000.0));
        }

        @Override
        public float getInterpolation(float input) {
            if (input <= 0.0f) return 0.0f;
            if (input >= 1.0f) return 1.0f;
            double val = evaluateRaw(input * mDurationSec) * mEndNormalization;
            if (!Double.isFinite(val)) return input;
            return (float) Math.max(0.0, Math.min(1.08, val));
        }

        private double evaluateRaw(double seconds) {
            double omega = (2.0 * Math.PI) / mResponse;
            double displacement = -1.0;
            double v0 = (mInitialVelocity - 1.0) / mResponse;

            if (Math.abs(mDamping - 1.0) < 1e-5) {
                double impulse = v0 + omega * displacement;
                double decay = Math.exp(-omega * seconds);
                return 1.0 + (displacement + impulse * seconds) * decay;
            }
            double decayRate = omega * mDamping;
            if (mDamping > 1.0) {
                double root = omega * Math.sqrt(mDamping * mDamping - 1.0);
                double slow = root - decayRate;
                double fast = -root - decayRate;
                double slowStart = (v0 - fast * displacement) / (slow - fast);
                return 1.0 + slowStart * Math.exp(slow * seconds)
                        + (displacement - slowStart) * Math.exp(fast * seconds);
            }
            double decay = Math.exp(-decayRate * seconds);
            double impulse = v0 + decayRate * displacement;
            double rate = omega * Math.sqrt(1.0 - mDamping * mDamping);
            double sine = (rate < 1e-6) ? seconds : (Math.sin(rate * seconds) / rate);
            double cosine = Math.cos(rate * seconds);
            return 1.0 + (displacement * cosine + impulse * sine) * decay;
        }
    }
}
