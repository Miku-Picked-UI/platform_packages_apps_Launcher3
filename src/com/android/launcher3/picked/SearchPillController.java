/*
 * SPDX-FileCopyrightText: 2026 Miku-Picked UI
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.launcher3.picked;

import android.content.ContentResolver;
import android.database.ContentObserver;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.ViewTreeObserver;

import com.android.launcher3.Launcher;
import com.android.launcher3.LauncherState;
import com.android.launcher3.R;
import com.android.launcher3.Workspace;
import com.android.launcher3.dragndrop.DragLayer;

import java.util.Locale;

/**
 * Miku-Picked UI: attaches the iOS 26 Search Pill to Launcher3's DragLayer, replacing the
 * workspace page indicator dots when enabled via Settings.Secure {@code picked_search_pill}.
 */
public final class SearchPillController implements ViewTreeObserver.OnPreDrawListener {
    public static final String SETTING_ENABLED = "picked_search_pill";
    public static final String SETTING_OFFSET_Y = "picked_search_pill_offset_y";
    public static final String SETTING_LANG = "picked_search_pill_lang";

    private static final Rect EMPTY_CLIP = new Rect();

    private final Launcher mLauncher;
    private final DragLayer mDragLayer;
    private final Workspace<?> mWorkspace;
    private final View mDotsView;
    private final SearchPillView mPill;
    private final int[] mBaseSize;
    private final int[] mLoc = new int[2];
    private final int[] mDragLoc = new int[2];
    private final Rect mClipCheck = new Rect();

    private boolean mEnabled;
    private float mOffsetYPx;
    private int mLastScroll = Integer.MIN_VALUE;
    private int mLastPage = -1;

    private final ContentObserver mObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange) {
            loadSettings();
        }
    };

    private SearchPillController(Launcher launcher, DragLayer dragLayer, Workspace<?> workspace) {
        mLauncher = launcher;
        mDragLayer = dragLayer;
        mWorkspace = workspace;
        mDotsView = dragLayer.findViewById(R.id.page_indicator);

        int shortSide = Math.min(
                launcher.getResources().getDisplayMetrics().widthPixels,
                launcher.getResources().getDisplayMetrics().heightPixels);
        mBaseSize = SearchPillView.size(shortSide);

        mPill = new SearchPillView(launcher, () -> {
            if (mLauncher.getStateManager().getState() == LauncherState.NORMAL) {
                mLauncher.getStateManager().goToState(LauncherState.ALL_APPS, true);
            }
        });
        mPill.setVisibility(View.GONE);
        DragLayer.LayoutParams lp = new DragLayer.LayoutParams(mBaseSize[0], mBaseSize[1]);
        lp.customPosition = true;
        mDragLayer.addView(mPill, lp);

        ContentResolver cr = launcher.getContentResolver();
        for (String key : new String[]{SETTING_ENABLED, SETTING_OFFSET_Y, SETTING_LANG}) {
            cr.registerContentObserver(Settings.Secure.getUriFor(key), false, mObserver);
        }
        mDragLayer.getViewTreeObserver().addOnPreDrawListener(this);
        loadSettings();
    }

    public static SearchPillController attach(Launcher launcher, DragLayer dragLayer,
            Workspace<?> workspace) {
        if (launcher == null || dragLayer == null || workspace == null) return null;
        return new SearchPillController(launcher, dragLayer, workspace);
    }

    public void destroy() {
        mLauncher.getContentResolver().unregisterContentObserver(mObserver);
        mDragLayer.getViewTreeObserver().removeOnPreDrawListener(this);
        if (mDotsView != null) {
            mDotsView.setClipBounds(null);
        }
        mDragLayer.removeView(mPill);
    }

    private void loadSettings() {
        ContentResolver cr = mLauncher.getContentResolver();
        mEnabled = Settings.Secure.getInt(cr, SETTING_ENABLED, 0) != 0;
        int offsetDp = Settings.Secure.getInt(cr, SETTING_OFFSET_Y, 0);
        offsetDp = Math.max(-300, Math.min(300, offsetDp));
        mOffsetYPx = offsetDp * mLauncher.getResources().getDisplayMetrics().density;

        String lang = Settings.Secure.getString(cr, SETTING_LANG);
        Locale locale = (lang != null && !lang.isEmpty())
                ? Locale.forLanguageTag(lang)
                : Locale.getDefault();
        mPill.setText(SearchPillView.label(locale));
        int w = mPill.widthFor(mBaseSize[0], mBaseSize[1]);
        mPill.setSize(w, mBaseSize[1]);

        if (!mEnabled) {
            mPill.setVisibility(View.GONE);
            if (mDotsView != null) {
                mDotsView.setClipBounds(null);
            }
        }
        mDragLayer.invalidate();
    }

    @Override
    public boolean onPreDraw() {
        if (!mEnabled || mDotsView == null) return true;

        if (!mDotsView.getClipBounds(mClipCheck) || !mClipCheck.isEmpty()) {
            mDotsView.setClipBounds(EMPTY_CLIP);
        }

        updatePages();

        float alpha = (mDotsView.isShown()
                && mLauncher.getStateManager().getState() == LauncherState.NORMAL)
                ? shownAlpha(mDotsView)
                : 0f;
        if (alpha <= 0.01f) {
            if (mPill.getVisibility() != View.GONE) {
                mPill.setVisibility(View.GONE);
            }
            return true;
        }

        mDotsView.getLocationInWindow(mLoc);
        mDragLayer.getLocationInWindow(mDragLoc);
        float centerX = (mLoc[0] - mDragLoc[0]) + (mDotsView.getWidth() * mDotsView.getScaleX()) / 2f;
        float centerY = (mLoc[1] - mDragLoc[1]) + (mDotsView.getHeight() * mDotsView.getScaleY()) / 2f;

        int pillW = mPill.getLayoutParams() != null ? mPill.getLayoutParams().width : mBaseSize[0];
        int pillH = mPill.getLayoutParams() != null ? mPill.getLayoutParams().height : mBaseSize[1];
        float tx = centerX - pillW / 2f;
        float ty = centerY - pillH / 2f - mOffsetYPx;

        if (mPill.getVisibility() != View.VISIBLE) {
            mPill.setVisibility(View.VISIBLE);
        }
        if (mPill.getTranslationX() != tx) {
            mPill.setTranslationX(tx);
        }
        if (mPill.getTranslationY() != ty) {
            mPill.setTranslationY(ty);
        }
        if (mPill.getAlpha() != alpha) {
            mPill.setAlpha(alpha);
            mPill.invalidate();
        }
        return true;
    }

    private void updatePages() {
        int count = mWorkspace.getPageCount();
        if (count <= 0) return;
        int current = mWorkspace.getCurrentPage();
        int scrollX = mWorkspace.getScrollX();
        float fractional = current;
        if (count > 1) {
            int firstScroll = mWorkspace.getScrollForPage(0);
            int lastScroll = mWorkspace.getScrollForPage(count - 1);
            int span = lastScroll - firstScroll;
            if (span != 0) {
                fractional = Math.max(0f, Math.min(count - 1f,
                        ((scrollX - firstScroll) / (float) span) * (count - 1f)));
            }
        }
        mPill.setPages(count, fractional);
        if (mLastScroll != Integer.MIN_VALUE && (scrollX != mLastScroll || current != mLastPage)) {
            mPill.pagesMoved();
        }
        mLastScroll = scrollX;
        mLastPage = current;
    }

    private static float shownAlpha(View view) {
        float alpha = 1f;
        while (view != null) {
            alpha *= view.getAlpha();
            view = view.getParent() instanceof View p ? p : null;
        }
        return alpha;
    }
}
