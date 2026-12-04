/*
 * Based on iOneUi by Orvex Studio (https://t.me/Orvex_Studio), licensed under GPL-3.0.
 * Copyright (C) 2026 Orvex Studio
 * Copyright (C) 2026 Miku-Picked UI
 *
 * Portions derived from CherryPick Icons (CPI-Kostubet-Edition) by Kostubet and its
 * contributors (https://github.com/Kostubet/CPI-Kostubet-Edition), licensed under GPL-3.0.
 */

package com.android.launcher3.picked;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewGroup;
import android.window.ScreenCaptureInternal;

/**
 * Hardware-accelerated Launcher DragLayer overlay that captures the live app window SurfaceControl
 * via {@link ScreenCaptureInternal#captureLayers} and renders it through Skia's 3x3 projective
 * homography ({@link AppWindowDeformation#writeProjectiveMatrix}) + liquid droplet capsule clip
 * ({@link Ba31kGenieMotion}), matching iOneUi's exact Genie funnel open &amp; close animation.
 */
public final class GenieWarpOverlayView extends View {
    private static final String TAG = "GenieWarpOverlayView";
    private static final float CAPTURE_SCALE = 0.32f;
    private static final float TARGET_FRAME_RATE = 120f;
    private static final float OPEN_HANDOFF_FRACTION = 0.85f;

    private static volatile Handler sCaptureHandler;

    private static final class CapturedFrame {
        final Bitmap bitmap;
        final BitmapShader shader;
        final int width;
        final int height;

        CapturedFrame(Bitmap bitmap) {
            this.bitmap = bitmap;
            this.shader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            this.width = bitmap.getWidth();
            this.height = bitmap.getHeight();
        }
    }

    private final Ba31kGenieMotion mGenie = new Ba31kGenieMotion();
    private final Matrix mProjMatrix = new Matrix();
    private final Matrix mShaderMatrix = new Matrix();
    private final float[] mScratch16 = new float[16];
    private final RectF mDrawRect = new RectF();
    private final RectF mSrcRectF = new RectF();
    private final Rect mContentCrop = new Rect();
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    private final boolean mOpening;
    private final boolean mDroplet;
    private final double mStrength;
    private final double mResponse;
    private final double mDamping;
    private final float mIconLeftFrac;
    private final float mIconWidthFrac;
    private final float mIconRow;
    private final RectF mTargetIconBounds = new RectF();
    private final Rect mCaptureCrop;
    private final Object mCaptureToken = new Object();
    private final float mCloseStiffness;
    private final float mCloseDamping;

    private final Object mLeashLock = new Object();
    private SurfaceControl mLeashCopy;
    private volatile CapturedFrame mFrame;
    private volatile boolean mSecure = false;
    private volatile boolean mDetached = false;
    private volatile float mLastOpenFraction = 0f;

    private boolean mHasProj = false;
    private boolean mWasDrawn = false;
    private float mCornerRadius = 0f;
    private float mBaseCornerRadius = 0f;
    private float mDrawAlpha = 0f;

    // Velocity tracking + self-driven parallel completion when WM/Launcher interrupts a close.
    private long mPrevUpdateNs = 0L;
    private final RectF mPrevRect = new RectF();
    private float mVelCx = 0f, mVelCy = 0f, mVelW = 0f, mVelH = 0f;
    private volatile boolean mParallelFinishing = false;
    private long mParallelStartNs = 0L;
    private long mParallelLastNs = 0L;
    private float mParallelStartW = 1f;
    private float mParallelStartDist = 1f;
    private float mParallelStartOpenFrac = 1f;
    private float mParallelStartAlpha = 1f;
    private final Choreographer.FrameCallback mParallelFrame = this::stepParallelFinish;
    private final Runnable mSafetyDetach = this::detach;

    private GenieWarpOverlayView(
            Context context,
            SurfaceControl leash,
            Rect captureCrop,
            RectF iconBounds,
            int screenWidth,
            int screenHeight,
            boolean opening) {
        super(context);
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        // Vote explicitly for 120Hz VRR while this animation overlay is attached so ARR/VRR
        // never drops Launcher to 60Hz/90Hz mid-spring.
        setRequestedFrameRate(TARGET_FRAME_RATE);

        mOpening = opening;
        mDroplet = IosAppMotion.isDropletEnabled(context);
        int mode = IosAppMotion.mode(context);
        // Strong visible Genie trapezoid funnel matching demo.mp4 (iOS 27 = 1.45, CPI = 1.25).
        mStrength = (mode == IosAppMotion.MODE_CPI_GENIE) ? 1.25 : 1.45;
        mResponse = opening
                ? IosAppMotion.openResponseSec(context)
                : IosAppMotion.closeResponseSec(context);
        mDamping = (mode == IosAppMotion.MODE_CPI_GENIE) ? 1.0 : IosAppMotion.damping(context);
        mCloseStiffness = IosAppMotion.closeStiffness(context);
        mCloseDamping = IosAppMotion.closeDamping(context);
        mTargetIconBounds.set(iconBounds);

        float sw = Math.max(1f, screenWidth);
        float sh = Math.max(1f, screenHeight);
        mIconLeftFrac = Math.max(0f, Math.min(1f, iconBounds.centerX() / sw));
        mIconWidthFrac = Math.max(0.04f, Math.min(0.6f, iconBounds.width() / sw));
        mIconRow = Math.max(-1f, Math.min(1f, (iconBounds.centerY() / sh) * 2f - 1f));
        // Transition leashes are boundless container layers in SurfaceFlinger: a non-empty
        // sourceCrop is mandatory or ScreenCaptureInternal.captureLayers fails with -22 (EINVAL).
        if (captureCrop != null && captureCrop.width() > 0 && captureCrop.height() > 0) {
            mCaptureCrop = new Rect(0, 0, captureCrop.width(), captureCrop.height());
        } else {
            mCaptureCrop = new Rect(0, 0, Math.max(1, screenWidth), Math.max(1, screenHeight));
        }

        try {
            if (leash != null && leash.isValid()) {
                mLeashCopy = new SurfaceControl(leash, "GenieWarpOverlay");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to copy leash for Genie warp", t);
            mLeashCopy = null;
        }
    }

    /**
     * Attaches a Genie warp overlay into {@code parent} (the Launcher DragLayer). If
     * {@code insertBelow} is a child of {@code parent} (such as FloatingIconView), inserts right
     * below it so the morphing app icon renders cleanly on top.
     */
    public static GenieWarpOverlayView attach(
            ViewGroup parent,
            View insertBelow,
            SurfaceControl leash,
            Rect captureCrop,
            RectF iconBounds,
            int screenWidth,
            int screenHeight,
            boolean opening) {
        if (parent == null || leash == null || !leash.isValid()) {
            return null;
        }
        GenieWarpOverlayView view = new GenieWarpOverlayView(
                parent.getContext(), leash, captureCrop, iconBounds,
                screenWidth, screenHeight, opening);
        if (view.mLeashCopy == null) {
            return null;
        }
        ViewGroup.LayoutParams lp = new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        int idx = (insertBelow != null) ? parent.indexOfChild(insertBelow) : -1;
        if (idx < 0) {
            // Keep FloatingIconView / FloatingWidgetView on top so the icon crossfades cleanly.
            for (int i = parent.getChildCount() - 1; i >= 0; i--) {
                String name = parent.getChildAt(i).getClass().getSimpleName();
                if (name.contains("Floating")) {
                    idx = i;
                }
            }
        }
        if (idx >= 0) {
            parent.addView(view, idx, lp);
        } else {
            parent.addView(view, lp);
        }
        view.triggerCaptures();
        // Safety watchdog: an aborted WM transition can never leave a stale overlay stuck on home.
        view.postDelayed(view.mSafetyDetach, 1600L);
        return view;
    }

    private static Handler getCaptureHandler() {
        Handler h = sCaptureHandler;
        if (h == null) {
            synchronized (GenieWarpOverlayView.class) {
                h = sCaptureHandler;
                if (h == null) {
                    HandlerThread ht = new HandlerThread("GenieCapture",
                            Process.THREAD_PRIORITY_URGENT_DISPLAY);
                    ht.start();
                    h = new Handler(ht.getLooper());
                    sCaptureHandler = h;
                }
            }
        }
        return h;
    }

    private void triggerCaptures() {
        Handler h = getCaptureHandler();
        long now = SystemClock.uptimeMillis();
        if (mOpening) {
            // Single capture at +16ms (with at most one retry if frame 0 is still blank) so we
            // never stall SurfaceFlinger mid-open or pay double-overdraw crossfade on Mali.
            h.postAtTime(() -> captureOpenInitial(true), mCaptureToken, now + 16L);
        } else {
            // Never block Launcher's UI thread with a synchronous SurfaceFlinger readback at
            // finger-lift: capture asynchronously at URGENT_DISPLAY priority so frame 0 renders
            // smoothly at 120Hz while the live leash bridges the single ~3-5ms capture frame.
            h.postAtTime(() -> captureOnce(false), mCaptureToken, now);
        }
    }

    private void captureOpenInitial(boolean allowRetry) {
        if (mDetached || mSecure) return;
        boolean captured = captureOnce(true);
        if (mDetached || mSecure) return;
        if (!captured && allowRetry && mLastOpenFraction < 0.65f) {
            Handler h = getCaptureHandler();
            h.postAtTime(() -> captureOpenInitial(false),
                    mCaptureToken, SystemClock.uptimeMillis() + 24L);
        }
    }

    private SurfaceControl takeLeash() {
        synchronized (mLeashLock) {
            SurfaceControl sc = mLeashCopy;
            mLeashCopy = null;
            return sc;
        }
    }

    private void releaseLeashAsync() {
        SurfaceControl sc = takeLeash();
        if (sc != null) {
            getCaptureHandler().post(() -> {
                try {
                    sc.release();
                } catch (Throwable ignored) {}
            });
        }
    }

    private boolean captureOnce(boolean checkVisible) {
        if (mDetached || mSecure) return false;
        SurfaceControl sc;
        synchronized (mLeashLock) {
            sc = mLeashCopy;
        }
        if (sc == null || !sc.isValid()) return false;
        try {
            ScreenCaptureInternal.LayerCaptureArgs args =
                    new ScreenCaptureInternal.LayerCaptureArgs.Builder(sc)
                            .setSourceCrop(mCaptureCrop)
                            .setFrameScale(CAPTURE_SCALE)
                            .build();
            ScreenCaptureInternal.ScreenshotHardwareBuffer buf =
                    ScreenCaptureInternal.captureLayers(args);
            if (buf == null) return false;
            if (buf.containsSecureLayers()) {
                mSecure = true;
                releaseLeashAsync();
                postInvalidate();
                return false;
            }
            Bitmap bmp = buf.asBitmap();
            if (bmp == null || bmp.getWidth() <= 1 || bmp.getHeight() <= 1) return false;
            if (mDetached) {
                bmp.recycle();
                return false;
            }
            // Skip completely transparent frame-0 captures on app open so we never flash blank.
            if (checkVisible && mFrame == null && !hasVisiblePixels(bmp)) {
                bmp.recycle();
                return false;
            }
            mFrame = new CapturedFrame(bmp);
            // We only need one clean capture; release our SurfaceControl copy right away.
            SurfaceControl toRelease = takeLeash();
            if (toRelease != null) {
                try {
                    toRelease.release();
                } catch (Throwable ignored) {}
            }
            postInvalidate();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "captureLayers failed", t);
            return false;
        }
    }

    private static boolean hasVisiblePixels(Bitmap bmp) {
        try {
            // Hardware bitmaps cannot call getPixel directly; copy a tiny 4x4 sample if needed.
            Bitmap sample = Bitmap.createScaledBitmap(bmp, 4, 4, false);
            Bitmap sw = (sample.getConfig() == Bitmap.Config.HARDWARE)
                    ? sample.copy(Bitmap.Config.ARGB_8888, false)
                    : sample;
            boolean visible = false;
            if (sw != null) {
                for (int y = 0; y < sw.getHeight() && !visible; y++) {
                    for (int x = 0; x < sw.getWidth(); x++) {
                        if ((sw.getPixel(x, y) >>> 24) > 16) {
                            visible = true;
                            break;
                        }
                    }
                }
                if (sw != sample) sw.recycle();
            }
            if (sample != bmp) sample.recycle();
            return visible;
        } catch (Throwable ignored) {
            return true;
        }
    }

    public boolean updateFrame(
            RectF rect, float openFraction, float baseCornerRadius, float alpha) {
        return updateFrame(rect, null, openFraction, baseCornerRadius, alpha);
    }

    /**
     * Updates the current animation frame.
     *
     * @param rect             Visible cropped window bounds in DragLayer coordinates.
     * @param contentCrop      Optional source crop within the captured full-window buffer so the
     *                         overlay aligns 1:1 with the real SurfaceControl crop during open.
     * @param openFraction     0 = icon size, 1 = full screen (works for both open and close).
     * @param baseCornerRadius Base corner radius in DragLayer pixels.
     * @param alpha            Target window alpha in [0, 1].
     * @return {@code true} if this overlay is actively drawing the warped window and the caller
     *         should hide the real SurfaceControl leash ({@code alpha = 0}) for this frame.
     */
    public boolean updateFrame(
            RectF rect, Rect contentCrop, float openFraction, float baseCornerRadius, float alpha) {
        if (mDetached || mParallelFinishing || rect == null
                || rect.width() < 1f || rect.height() < 1f) {
            return false;
        }
        long nowNs = System.nanoTime();
        if (mPrevUpdateNs > 0L && !mPrevRect.isEmpty()) {
            float dt = (nowNs - mPrevUpdateNs) * 1e-9f;
            if (dt > 0.001f && dt < 0.1f) {
                float blend = 0.5f;
                mVelCx = mVelCx * (1f - blend) + ((rect.centerX() - mPrevRect.centerX()) / dt) * blend;
                mVelCy = mVelCy * (1f - blend) + ((rect.centerY() - mPrevRect.centerY()) / dt) * blend;
                mVelW = mVelW * (1f - blend) + ((rect.width() - mPrevRect.width()) / dt) * blend;
                mVelH = mVelH * (1f - blend) + ((rect.height() - mPrevRect.height()) / dt) * blend;
            }
        }
        mPrevUpdateNs = nowNs;
        mPrevRect.set(rect);
        mBaseCornerRadius = baseCornerRadius;
        mDrawRect.set(rect);
        if (contentCrop != null && contentCrop.width() > 0 && contentCrop.height() > 0) {
            mContentCrop.set(contentCrop);
        } else {
            mContentCrop.setEmpty();
        }
        mDrawAlpha = Math.max(0f, Math.min(1f, alpha));
        mLastOpenFraction = Math.max(0f, Math.min(1f, openFraction));

        AppWindowDeformation def = mGenie.sample(
                mLastOpenFraction,
                mIconLeftFrac,
                mIconWidthFrac,
                mIconRow,
                mStrength,
                mResponse,
                mDamping,
                1.0,
                mOpening,
                nowNs);

        // On app open, smoothly relax Genie warp to identity before handoff at 0.85 so the real
        // live SurfaceControl takes over for the full-screen settle at 0ms GPU cost.
        if (mOpening && def != null && mLastOpenFraction > 0.68f) {
            float remain = Math.max(0f, (0.84f - mLastOpenFraction) / 0.16f);
            def = AppWindowDeformation.lerpToIdentity(def, remain);
        }

        if (def != null && def != AppWindowDeformation.IDENTITY
                && def.isVisible(rect.width(), rect.height())) {
            mHasProj = def.writeProjectiveMatrix(
                    mProjMatrix, rect.left, rect.top, rect.width(), rect.height(), mScratch16);
        } else {
            mHasProj = false;
            mProjMatrix.reset();
        }

        if (mDroplet) {
            float droplet = Ba31kGenieMotion.droplet(mLastOpenFraction, mOpening, 1.0);
            float maxCapsule = Math.min(rect.width(), rect.height()) * 0.5f;
            float clampedBase = Math.min(baseCornerRadius, maxCapsule);
            mCornerRadius = clampedBase + (maxCapsule - clampedBase) * droplet * 0.92f;
        } else {
            mCornerRadius = Math.min(baseCornerRadius, Math.min(rect.width(), rect.height()) * 0.5f);
        }

        boolean active = isActive();
        if (active || mWasDrawn) {
            invalidate();
        }
        return active;
    }

    public boolean isActive() {
        if (mDetached || mSecure || mDrawAlpha <= 0.01f) return false;
        CapturedFrame frame = mFrame;
        if (frame == null || frame.bitmap.isRecycled()) return false;
        if (mOpening && mLastOpenFraction >= OPEN_HANDOFF_FRACTION) return false;
        return true;
    }

    /** Returns true when this closing overlay has already arrived near its target icon. */
    public boolean isNearTarget() {
        if (mOpening || mDetached || mDrawRect.isEmpty() || mTargetIconBounds.isEmpty()) {
            return true;
        }
        float dist = (float) Math.hypot(
                mDrawRect.centerX() - mTargetIconBounds.centerX(),
                mDrawRect.centerY() - mTargetIconBounds.centerY());
        float tol = Math.max(24f, mTargetIconBounds.width() * 0.35f);
        return dist <= tol && mLastOpenFraction <= 0.14f;
    }

    private void computeSrcRect(int bw, int bh, RectF out) {
        if (mContentCrop.isEmpty() || mCaptureCrop.width() <= 0 || mCaptureCrop.height() <= 0) {
            out.set(0f, 0f, bw, bh);
            return;
        }
        float sx = bw / (float) mCaptureCrop.width();
        float sy = bh / (float) mCaptureCrop.height();
        float l = Math.max(0f, Math.min(bw - 1f, mContentCrop.left * sx));
        float t = Math.max(0f, Math.min(bh - 1f, mContentCrop.top * sy));
        float r = Math.max(l + 1f, Math.min((float) bw, mContentCrop.right * sx));
        float b = Math.max(t + 1f, Math.min((float) bh, mContentCrop.bottom * sy));
        out.set(l, t, r, b);
    }

    private void drawFrame(Canvas canvas, CapturedFrame frame, float alpha) {
        int a = Math.round(alpha * 255f);
        if (a <= 0) return;
        computeSrcRect(frame.width, frame.height, mSrcRectF);
        mShaderMatrix.setRectToRect(mSrcRectF, mDrawRect, Matrix.ScaleToFit.FILL);
        frame.shader.setLocalMatrix(mShaderMatrix);
        mPaint.setShader(frame.shader);
        mPaint.setAlpha(a);
        // Single-pass analytic GPU rounded rect via BitmapShader (avoids per-frame clipPath
        // stencil/mask rasterization under the 3x3 projective homography).
        canvas.drawRoundRect(mDrawRect, mCornerRadius, mCornerRadius, mPaint);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!isActive()) {
            mWasDrawn = false;
            return;
        }
        CapturedFrame frame = mFrame;
        if (frame == null || frame.bitmap.isRecycled()) {
            mWasDrawn = false;
            return;
        }
        mWasDrawn = true;

        canvas.save();
        if (mHasProj) {
            canvas.concat(mProjMatrix);
        }
        drawFrame(canvas, frame, mDrawAlpha);
        mPaint.setShader(null);
        canvas.restore();
    }

    /**
     * Hands this closing overlay over to an independent self-driven 120Hz Choreographer spring
     * loop so it finishes flying smoothly into its icon in parallel even after WM/Launcher ends
     * or cancels the closing transition (e.g. when the user immediately taps another app).
     */
    public void finishInParallel() {
        if (mDetached || mParallelFinishing) return;
        CapturedFrame frame = mFrame;
        boolean hasPendingCapture;
        synchronized (mLeashLock) {
            hasPendingCapture = (frame == null && mLeashCopy != null && mLeashCopy.isValid());
        }
        if (mOpening || mSecure || (frame == null && !hasPendingCapture)
                || (frame != null && frame.bitmap.isRecycled())
                || mDrawRect.isEmpty() || mTargetIconBounds.isEmpty() || mDrawAlpha <= 0.02f) {
            detach();
            return;
        }
        mParallelFinishing = true;
        if (frame != null) {
            // Capture already finished: release SurfaceControl immediately for zero WM contention.
            getCaptureHandler().removeCallbacksAndMessages(mCaptureToken);
            releaseLeashAsync();
        }
        long now = System.nanoTime();
        mParallelStartNs = now;
        mParallelLastNs = 0L;
        mParallelStartW = Math.max(mDrawRect.width(), mTargetIconBounds.width() + 1f);
        mParallelStartDist = Math.max(1f, (float) Math.hypot(
                mDrawRect.centerX() - mTargetIconBounds.centerX(),
                mDrawRect.centerY() - mTargetIconBounds.centerY()));
        mParallelStartOpenFrac = Math.max(0.08f, mLastOpenFraction);
        mParallelStartAlpha = Math.max(mDrawAlpha, 0.85f);

        // Zero opposing velocities so an interrupted swipe-up never jumps upward away from the icon.
        float dxToTarget = mTargetIconBounds.centerX() - mDrawRect.centerX();
        float dyToTarget = mTargetIconBounds.centerY() - mDrawRect.centerY();
        if (dxToTarget * mVelCx < 0f) mVelCx = 0f;
        if (dyToTarget * mVelCy < 0f) mVelCy = 0f;
        mVelCx = Math.max(-2200f, Math.min(2200f, mVelCx));
        mVelCy = Math.max(-3000f, Math.min(3000f, mVelCy));
        mVelW = Math.max(-3500f, Math.min(500f, mVelW));
        mVelH = Math.max(-5000f, Math.min(500f, mVelH));

        removeCallbacks(mSafetyDetach);
        postDelayed(mSafetyDetach, 1400L);
        Choreographer.getInstance().removeFrameCallback(mParallelFrame);
        Choreographer.getInstance().postFrameCallback(mParallelFrame);
    }

    public boolean isFinishingInParallel() {
        return mParallelFinishing;
    }

    private void stepParallelFinish(long frameTimeNanos) {
        if (mDetached || !mParallelFinishing) return;
        float dt = (mParallelLastNs == 0L)
                ? (1f / 120f)
                : Math.min(0.025f, Math.max(0.002f, (frameTimeNanos - mParallelLastNs) * 1e-9f));
        mParallelLastNs = frameTimeNanos;

        float cx = mDrawRect.centerX();
        float cy = mDrawRect.centerY();
        float w = mDrawRect.width();
        float h = mDrawRect.height();

        float targetCx = mTargetIconBounds.centerX();
        float targetCy = mTargetIconBounds.centerY();
        float targetW = Math.max(1f, mTargetIconBounds.width());
        float targetH = Math.max(1f, mTargetIconBounds.height());

        // Match RectFSpringAnim iOS spring ratios: X/Y slightly faster than size so the window
        // always arrives at the icon before fading out.
        float kx = mCloseStiffness * 1.15f;
        float ky = mCloseStiffness * 1.12f;
        float ks = mCloseStiffness * 0.96f;
        float cxDamp = 2f * Math.min(0.96f, mCloseDamping * 1.06f) * (float) Math.sqrt(kx);
        float cyDamp = 2f * Math.min(0.95f, mCloseDamping * 1.02f) * (float) Math.sqrt(ky);
        float csDamp = 2f * Math.min(0.96f, mCloseDamping * 1.02f) * (float) Math.sqrt(ks);

        // Semi-implicit Euler sub-steps (2x) for unconditionally stable 120Hz spring physics.
        float subDt = dt * 0.5f;
        for (int i = 0; i < 2; i++) {
            mVelCx += (-kx * (cx - targetCx) - cxDamp * mVelCx) * subDt;
            mVelCy += (-ky * (cy - targetCy) - cyDamp * mVelCy) * subDt;
            mVelW += (-ks * (w - targetW) - csDamp * mVelW) * subDt;
            mVelH += (-ks * (h - targetH) - csDamp * mVelH) * subDt;
            cx += mVelCx * subDt;
            cy += mVelCy * subDt;
            w = Math.max(targetW * 0.65f, w + mVelW * subDt);
            h = Math.max(targetH * 0.65f, h + mVelH * subDt);
        }

        mDrawRect.set(cx - w * 0.5f, cy - h * 0.5f, cx + w * 0.5f, cy + h * 0.5f);
        float span = Math.max(1f, mParallelStartW - targetW);
        float sizeFrac = Math.max(0f, Math.min(1f, (w - targetW) / span));
        float distNow = (float) Math.hypot(cx - targetCx, cy - targetCy);
        float posFrac = Math.max(0f, Math.min(1f, distNow / mParallelStartDist));
        float fracLeft = Math.max(sizeFrac, posFrac);
        mLastOpenFraction = mParallelStartOpenFrac * fracLeft;
        float progress = 1f - mLastOpenFraction;
        mDrawAlpha = Math.min(mParallelStartAlpha,
                1f - Math.max(0f, Math.min(1f, (progress - 0.78f) / 0.19f)));

        AppWindowDeformation def = mGenie.sample(
                mLastOpenFraction,
                mIconLeftFrac,
                mIconWidthFrac,
                mIconRow,
                mStrength,
                mResponse,
                mDamping,
                1.0,
                false,
                frameTimeNanos);
        if (def != null && def != AppWindowDeformation.IDENTITY
                && def.isVisible(w, h)) {
            mHasProj = def.writeProjectiveMatrix(
                    mProjMatrix, mDrawRect.left, mDrawRect.top, w, h, mScratch16);
        } else {
            mHasProj = false;
            mProjMatrix.reset();
        }
        float maxCapsule = Math.min(w, h) * 0.5f;
        if (mDroplet) {
            float droplet = Ba31kGenieMotion.droplet(mLastOpenFraction, false, 1.0);
            float base = Math.min(Math.max(mBaseCornerRadius, maxCapsule * progress), maxCapsule);
            mCornerRadius = base + (maxCapsule - base) * droplet * 0.92f;
        } else {
            mCornerRadius = Math.min(mBaseCornerRadius, maxCapsule);
        }

        long elapsedNs = System.nanoTime() - mParallelStartNs;
        boolean settled = (distNow < 2.5f
                && Math.abs(w - targetW) < 2.5f
                && Math.abs(mVelCx) < 50f
                && Math.abs(mVelCy) < 50f)
                || (mDrawAlpha <= 0.01f && distNow < Math.max(18f, targetW * 0.30f))
                || elapsedNs > 1_200_000_000L;

        if (isActive() || mWasDrawn) {
            invalidate();
        }
        if (settled) {
            detach();
        } else {
            Choreographer.getInstance().postFrameCallback(mParallelFrame);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        detach();
    }

    public void detach() {
        if (mDetached) return;
        mDetached = true;
        mParallelFinishing = false;
        mWasDrawn = false;
        setRequestedFrameRate(0f);
        Choreographer.getInstance().removeFrameCallback(mParallelFrame);
        removeCallbacks(mSafetyDetach);
        getCaptureHandler().removeCallbacksAndMessages(mCaptureToken);
        ViewGroup parent = (ViewGroup) getParent();
        if (parent != null) {
            parent.removeView(this);
        }
        releaseLeashAsync();
        mPaint.setShader(null);
        mFrame = null;
    }
}
