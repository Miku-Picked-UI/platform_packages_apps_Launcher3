/*
 * SPDX-FileCopyrightText: 2026 Miku-Picked UI
 * SPDX-License-Identifier: Apache-2.0
 *
 * Native Launcher3 port of Search Pill (reverse-engineered from SearchPill by dev.flexy):
 * iOS 26 style frosted / Liquid Glass search pill above the dock, replacing the page indicator
 * dots and morphing smoothly into page dots while swiping between home screen pages.
 */

package com.android.launcher3.picked;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

import com.android.launcher3.Launcher;
import com.android.launcher3.LauncherState;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Floating iOS-style Search pill that morphs into page indicator dots when swiping.
 */
final class SearchPillView extends FrameLayout {
    private static final long DOTS_HOLD_MS = 900L;
    private static final int LABEL_WEIGHT = 700;
    private static final String REFERENCE = "Search";

    private final GradientDrawable mShape = new GradientDrawable();
    private final Content mContent;
    private final Runnable mDotsOff = () -> showDots(false);

    private ValueAnimator mDotsAnimator;
    private boolean mDotsWanted;
    private int mLabelWidth = -1;

    SearchPillView(Context context, Runnable onTap) {
        super(context);
        mShape.setColor(Content.FILL);
        mShape.setCornerRadius(10000f);
        setBackground(mShape);

        mContent = new Content(context, this);
        addView(mContent, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setClickable(true);
        setContentDescription(mContent.label);
        setOnClickListener(v -> {
            if (onTap != null) {
                onTap.run();
            } else {
                openSearch(context);
            }
        });
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        mShape.setCornerRadius(h / 2f);
    }

    void setText(String text) {
        if (text != null && !text.equals(mContent.label)) {
            mContent.label = text;
            setContentDescription(text);
            mContent.invalidate();
        }
    }

    void setSize(int width, int height) {
        mLabelWidth = width;
        ViewGroup.LayoutParams lp = getLayoutParams();
        if (lp != null) {
            if (lp.height != height) {
                lp.height = height;
                lp.width = targetWidth(height);
                setLayoutParams(lp);
                return;
            }
            applyWidth();
        }
    }

    private int targetWidth(int height) {
        float dots = mContent.pages > 1 ? Math.max(0f, Math.min(1f, mContent.dots)) : 0f;
        if (mLabelWidth <= 0 || dots <= 0f) {
            return mLabelWidth;
        }
        return Math.round(dots * (dotsWidth(mContent.pages, height) - mLabelWidth) + mLabelWidth);
    }

    private float dotsWidth(int pages, int height) {
        float dot = height * Content.DOT;
        float w = (0.9f * height) + dot + ((pages - 1) * dot * Content.DOT_PITCH);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        return Math.max(height, Math.min(w, screenW > 0 ? screenW * 0.8f : w));
    }

    private void applyWidth() {
        ViewGroup.LayoutParams lp = getLayoutParams();
        if (lp != null && mLabelWidth > 0) {
            int target = targetWidth(getHeight() > 0 ? getHeight() : lp.height);
            if (target > 0 && (lp.width != target || getWidth() != target)) {
                lp.width = target;
                if (getWidth() > 0 && !isLayoutRequested()) {
                    setRight(getLeft() + target);
                    View child = getChildAt(0);
                    if (child != null) {
                        child.setRight(child.getLeft() + target);
                    }
                    invalidate();
                    if (getParent() instanceof View parent) {
                        parent.invalidate();
                    }
                    return;
                }
                requestLayout();
            }
        }
    }

    void setPages(int count, float page) {
        if (mContent.pages != count || Math.abs(mContent.page - page) >= 0.002f) {
            boolean countChanged = mContent.pages != count;
            mContent.pages = count;
            mContent.page = page;
            if (mContent.dots > 0f) {
                mContent.invalidate();
                if (countChanged) {
                    applyWidth();
                }
            }
        }
    }

    void pagesMoved() {
        if (mContent.pages > 1) {
            removeCallbacks(mDotsOff);
            postDelayed(mDotsOff, DOTS_HOLD_MS);
            showDots(true);
        }
    }

    private void showDots(boolean show) {
        if (mDotsWanted == show) return;
        mDotsWanted = show;
        if (mDotsAnimator != null) {
            mDotsAnimator.cancel();
        }
        ValueAnimator anim = ValueAnimator.ofFloat(mContent.dots, show ? 1f : 0f);
        anim.setDuration(show ? 260L : 320L);
        anim.setInterpolator(new DecelerateInterpolator(1.5f));
        anim.addUpdateListener(a -> {
            mContent.dots = (Float) a.getAnimatedValue();
            mContent.invalidate();
            applyWidth();
        });
        mDotsAnimator = anim;
        anim.start();
    }

    int widthFor(int baseWidth, int height) {
        return Math.max(
                Math.round(height * 1.6f),
                Math.round(mContent.contentWidth(mContent.label, height)
                        + (baseWidth - mContent.contentWidth(REFERENCE, height))));
    }

    static int[] size(int shortSidePx) {
        return new int[]{Math.round(shortSidePx * 0.227f), Math.round(shortSidePx * 0.077f)};
    }

    static String label(Locale locale) {
        String lang = locale.getLanguage();
        String country = locale.getCountry();
        switch (lang) {
            case "ru": return "\u041f\u043e\u0438\u0441\u043a";
            case "uk": return "\u041f\u043e\u0448\u0443\u043a";
            case "be": return "\u041f\u043e\u0448\u0443\u043a";
            case "kk": return "\u0406\u0437\u0434\u0435\u0443";
            case "fr": return "Rechercher";
            case "de": return "Suchen";
            case "es": return "Buscar";
            case "pt": return "PT".equals(country) ? "Pesquisar" : "Buscar";
            case "it": return "Cerca";
            case "nl": return "Zoek";
            case "pl": return "Szukaj";
            case "cs": return "Hledat";
            case "tr": return "Ara";
            case "in":
            case "id":
            case "ms": return "Cari";
            case "vi": return "T\u00ecm ki\u1ebfm";
            case "ar": return "\u0628\u062d\u062b";
            case "iw":
            case "he": return "\u05d7\u05d9\u05e4\u05d5\u05e9";
            case "ja": return "\u691c\u7d22";
            case "ko": return "\uac80\uc0c9";
            case "zh":
                return ("TW".equals(country) || "HK".equals(country) || "MO".equals(country)
                        || "Hant".equals(locale.getScript())) ? "\u641c\u5c0b" : "\u641c\u7d22";
            default: return REFERENCE;
        }
    }

    static void openSearch(Context context) {
        if (context instanceof Launcher launcher) {
            launcher.getStateManager().goToState(LauncherState.ALL_APPS, true);
            return;
        }
        Intent[] intents = new Intent[]{
            new Intent(Intent.ACTION_SEARCH).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            new Intent("android.search.action.GLOBAL_SEARCH").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            new Intent(Intent.ACTION_WEB_SEARCH).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        };
        for (Intent intent : intents) {
            try {
                context.startActivity(intent);
                return;
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean systemLiquidGlassOn() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method getBool = sp.getMethod("getBoolean", String.class, boolean.class);
            return Boolean.TRUE.equals(getBool.invoke(null, "persist.sys.penguin.liquid_glass", false));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final class Content extends View {
        static final float DOT = 0.2f;
        static final float DOT_PITCH = 2.3f;
        static final int FILL = 0x40707076;
        private static final int INK = 0xC3FFFFFF;
        private static final int RIM = 0x40FFFFFF;

        private final SearchPillView mPill;
        private final Paint mRim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mInk = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        private final Paint mGlass = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mDot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();
        private final Rect mCapBounds = new Rect();

        private Drawable mBlur;
        private boolean mBlurTried;

        String label;
        float textSize = 0.44f;
        float dots;
        int pages;
        float page;

        Content(Context context, SearchPillView pill) {
            super(context);
            mPill = pill;
            mRim.setStyle(Paint.Style.STROKE);
            mRim.setColor(RIM);
            mInk.setColor(INK);
            mInk.setTypeface(Typeface.create(Typeface.DEFAULT, LABEL_WEIGHT, false));
            mGlass.setStyle(Paint.Style.STROKE);
            mGlass.setStrokeCap(Paint.Cap.ROUND);
            mGlass.setColor(INK);
            label = label(Locale.getDefault());
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (!mBlurTried) {
                mBlurTried = true;
                mBlur = createBackgroundBlur();
            }
        }

        private Drawable createBackgroundBlur() {
            try {
                Method getRoot = View.class.getDeclaredMethod("getViewRootImpl");
                getRoot.setAccessible(true);
                Object root = getRoot.invoke(this);
                if (root == null) return null;
                Method create = root.getClass().getDeclaredMethod("createBackgroundBlurDrawable");
                create.setAccessible(true);
                Drawable d = (Drawable) create.invoke(root);
                Class<?> cls = d.getClass();
                cls.getDeclaredMethod("setBlurRadius", int.class).invoke(d, 28);
                cls.getDeclaredMethod("setColor", int.class).invoke(d, 0);
                cls.getDeclaredMethod("setPorterDuffMode", PorterDuff.Mode.class)
                        .invoke(d, PorterDuff.Mode.SRC_OVER);
                d.setCallback(this);
                return d;
            } catch (Throwable ignored) {
                return null;
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float width = getWidth();
            float height = getHeight();
            if (width <= 0f || height <= 0f) return;

            float radius = height / 2f;
            if (mBlur != null) {
                try {
                    mBlur.getClass().getDeclaredMethod("setCornerRadius", float.class)
                            .invoke(mBlur, radius);
                } catch (Throwable ignored) {
                }
                mBlur.setBounds(0, 0, Math.round(width), Math.round(height));
                mBlur.setAlpha(Math.round(255f * Math.min(1f, mPill.getAlpha())));
                mBlur.draw(canvas);
            }

            // Skip the flat white rim when SurfaceFlinger's Liquid Glass draws its own specular rim.
            if (!systemLiquidGlassOn()) {
                float stroke = Math.max(1f, 0.015f * height);
                mRect.set(stroke / 2f, stroke / 2f, width - stroke / 2f, height - stroke / 2f);
                mRim.setStrokeWidth(stroke);
                float r = mRect.height() / 2f;
                canvas.drawRoundRect(mRect, r, r, mRim);
            }

            float dotsAlpha = pages > 1 ? Math.max(0f, Math.min(1f, dots)) : 0f;
            if (dotsAlpha > 0.004f) {
                drawDots(canvas, width, height, dotsAlpha);
            }
            if (dotsAlpha < 0.996f) {
                int alpha = Math.round(195f * (1f - dotsAlpha));
                mInk.setAlpha(alpha);
                mGlass.setAlpha(alpha);
                int save = -1;
                if (dotsAlpha > 0f) {
                    save = canvas.save();
                    float s = 1f - dotsAlpha * 0.12f;
                    canvas.scale(s, s, width / 2f, height / 2f);
                }
                mInk.setTextSize(textSize * height);
                String cap = capOf(label);
                mInk.getTextBounds(cap, 0, 1, mCapBounds);
                float capH = Math.max(1f, mCapBounds.height());
                float baseline = height / 2f - (mCapBounds.top + mCapBounds.bottom) / 2f;
                float top = baseline + mCapBounds.top;
                float textW = mInk.measureText(label);
                float gap = capH * 0.38f;
                float startX = (width - (capH + gap + textW)) / 2f;
                boolean isRtl = rtl(label);
                float iconX = isRtl ? startX + textW + gap : startX;
                float textX = isRtl ? startX
                        : (startX + capH + gap) - (cap.equals(label) ? mCapBounds.left : 0);

                float stroke = 0.16f * capH;
                mGlass.setStrokeWidth(stroke);
                float r = ((0.74f * capH) - stroke) / 2f;
                float cx = iconX + stroke / 2f + r;
                float cy = top + stroke / 2f + r;
                canvas.drawCircle(cx, cy, r, mGlass);
                float diag = 0.7071f * r;
                canvas.drawLine(cx + diag, cy + diag,
                        iconX + capH - stroke / 2f, baseline - stroke / 2f, mGlass);
                canvas.drawText(label, textX, baseline, mInk);
                if (save >= 0) {
                    canvas.restoreToCount(save);
                }
            }
        }

        private String capOf(String s) {
            return (s.length() > 0 && Character.isUpperCase(s.charAt(0))) ? s : "H";
        }

        float contentWidth(String s, float height) {
            mInk.setTextSize(textSize * height);
            mInk.getTextBounds(capOf(s), 0, 1, mCapBounds);
            float capH = Math.max(1f, mCapBounds.height());
            return capH + 0.38f * capH + mInk.measureText(s);
        }

        private static boolean rtl(String s) {
            if (s.isEmpty()) return false;
            byte dir = Character.getDirectionality(s.charAt(0));
            return dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                    || dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC;
        }

        private void drawDots(Canvas canvas, float width, float height, float progress) {
            int count = pages;
            float dot = height * DOT;
            float pitch = DOT_PITCH * dot;
            float maxW = width - 0.56f * height;
            float totalW = (count - 1) * pitch + dot;
            if (totalW > maxW && count > 1) {
                float scale = maxW / totalW;
                pitch *= scale;
                dot = Math.max(0.07f * height, dot * scale);
            }
            float startX = (width - (count - 1) * pitch) / 2f;
            float cy = height / 2f;
            float s = 0.8f + DOT * progress;
            int save = canvas.save();
            canvas.scale(s, s, width / 2f, cy);
            for (int i = 0; i < count; i++) {
                float active = Math.max(
                        Math.max(Math.max(0f, 1f - Math.abs(i - page)),
                                Math.max(0f, 1f - Math.abs((i - page) + count))),
                        Math.max(0f, 1f - Math.abs((i - page) - count)));
                mDot.setColor(0x00FFFFFF);
                mDot.setAlpha(Math.round((active * 140f + 77f) * progress));
                canvas.drawCircle(startX + i * pitch, cy, dot / 2f, mDot);
            }
            canvas.restoreToCount(save);
        }
    }
}
