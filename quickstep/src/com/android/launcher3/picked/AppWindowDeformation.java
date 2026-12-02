/*
 * Based on iOneUi by Orvex Studio (https://t.me/Orvex_Studio), licensed under GPL-3.0.
 * Copyright (C) 2026 Orvex Studio
 * Copyright (C) 2026 Miku-Picked UI
 *
 * Portions derived from CherryPick Icons (CPI-Kostubet-Edition) by Kostubet and its
 * contributors (https://github.com/Kostubet/CPI-Kostubet-Edition), licensed under GPL-3.0.
 */

package com.android.launcher3.picked;

import android.graphics.Matrix;

import java.util.Arrays;

/**
 * 1:1 port of iOneUi / CherryPick Icons {@code AppWindowDeformation}: computes the 3x3 projective
 * homography matrix (identical to Skia's {@code SkM44}) that produces true 3D perspective trapezoid
 * Genie funnel deformation toward the launching/closing icon.
 */
public final class AppWindowDeformation {
    public static final AppWindowDeformation IDENTITY =
            new AppWindowDeformation(0.0f, 0.0f, 1.0f, 1.0f, 0.5f, 0.5f);

    public final float topOffset;
    public final float bottomOffset;
    public final float topWidth;
    public final float bottomWidth;
    public final float topCenter;
    public final float bottomCenter;

    public AppWindowDeformation(
            float topOffset,
            float bottomOffset,
            float topWidth,
            float bottomWidth,
            float topCenter,
            float bottomCenter) {
        this.topOffset = topOffset;
        this.bottomOffset = bottomOffset;
        this.topWidth = topWidth;
        this.bottomWidth = bottomWidth;
        this.topCenter = topCenter;
        this.bottomCenter = bottomCenter;
    }

    public boolean isVisible(float width, float height) {
        float maxVert = Math.max(Math.abs(topOffset), Math.abs(bottomOffset)) * height;
        if (maxVert >= 0.35f) {
            return true;
        }
        float maxHoriz = Math.max(
                Math.max(Math.abs(topCenter - 0.5f), Math.abs(bottomCenter - 0.5f)),
                Math.max(Math.abs(topWidth - 1.0f) * 0.5f, Math.abs(bottomWidth - 1.0f) * 0.5f));
        return maxHoriz * width >= 0.35f;
    }

    /** Smoothly relaxes {@code src} toward {@link #IDENTITY} by {@code remain} in [0..1]. */
    public static AppWindowDeformation lerpToIdentity(AppWindowDeformation src, float remain) {
        if (src == null || src == IDENTITY || !Float.isFinite(remain) || remain <= 0.004f) {
            return IDENTITY;
        }
        if (remain >= 0.999f) {
            return src;
        }
        return new AppWindowDeformation(
                src.topOffset * remain,
                src.bottomOffset * remain,
                1.0f + (src.topWidth - 1.0f) * remain,
                1.0f + (src.bottomWidth - 1.0f) * remain,
                0.5f + (src.topCenter - 0.5f) * remain,
                0.5f + (src.bottomCenter - 0.5f) * remain);
    }

    public void writeMatrix(float[] out, float left, float top, float width, float height) {
        float topFactor = 1.0f / topWidth;
        float bottomFactor = 1.0f / bottomWidth;
        float perspective = (bottomFactor - topFactor) / height;
        float topY = (top + topOffset * height) * topFactor;
        float bottomY = (top + height + bottomOffset * height) * bottomFactor;
        float centerX = left + 0.5f * width;
        float topX = (left + topCenter * width) * topFactor - centerX;
        float bottomX = (left + bottomCenter * width) * bottomFactor - centerX;
        float dx = (bottomX - topX) / height;
        float dy = (bottomY - topY) / height;
        Arrays.fill(out, 0.0f);
        out[0] = 1.0f;
        out[1] = dx;
        out[3] = topX - dx * top;
        out[5] = dy;
        out[7] = topY - dy * top;
        out[10] = 1.0f;
        out[13] = perspective;
        out[15] = topFactor - perspective * top;
    }

    /**
     * Writes the exact 3x3 projective homography matrix into {@code out} for hardware
     * {@link android.graphics.Canvas#concat(Matrix)}.
     */
    public boolean writeProjectiveMatrix(
            Matrix out, float left, float top, float width, float height, float[] scratch16) {
        if (width <= 0.0f || height <= 0.0f) {
            return false;
        }
        float[] buf = (scratch16 != null && scratch16.length >= 16) ? scratch16 : new float[16];
        writeMatrix(buf, left, top, width, height);
        if (!allFinite(buf)) {
            return false;
        }
        buf[2] = buf[3];
        buf[3] = buf[4];
        buf[4] = buf[5];
        buf[5] = buf[7];
        buf[6] = buf[12];
        buf[7] = buf[13];
        buf[8] = buf[15];
        out.setValues(buf);
        return true;
    }

    public static boolean allFinite(float[] arr) {
        for (float v : arr) {
            if (!Float.isFinite(v)) {
                return false;
            }
        }
        return true;
    }
}
