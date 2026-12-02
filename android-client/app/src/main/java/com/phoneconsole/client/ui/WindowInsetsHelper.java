package com.phoneconsole.client.ui;

import android.app.Activity;
import android.content.res.Configuration;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

/**
 * 统一处理安卓状态栏、手势导航条、软键盘 (IME) 及横竖屏挖孔屏 / 刘海屏（DisplayCutout）安全区避让。
 * 兼容 minSdk 21 ~ compileSdk 34，不依赖任何第三方库。
 */
public final class WindowInsetsHelper {

    private WindowInsetsHelper() {
    }

    public static void attach(
            @NonNull Activity activity,
            @NonNull View rootContainer,
            @Nullable View topBar,
            @Nullable View pageContainer,
            @Nullable View bottomNavBar,
            @Nullable View sideNavRail
    ) {
        attach(activity, rootContainer, topBar, pageContainer, bottomNavBar, sideNavRail, null, null);
    }

    public static void attach(
            @NonNull Activity activity,
            @NonNull View rootContainer,
            @Nullable View topBar,
            @Nullable View pageContainer,
            @Nullable View bottomNavBar,
            @Nullable View sideNavRail,
            @Nullable View sheetThemeCard,
            @Nullable View sheetSettingsCard
    ) {
        WindowCompat.setDecorFitsSystemWindows(activity.getWindow(), false);
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(activity.getWindow(), rootContainer);
        if (controller != null) {
            controller.setAppearanceLightStatusBars(false);
            controller.setAppearanceLightNavigationBars(false);
        }

        final int topBarPadLeft = topBar != null ? topBar.getPaddingLeft() : 0;
        final int topBarPadTop = topBar != null ? topBar.getPaddingTop() : 0;
        final int topBarPadRight = topBar != null ? topBar.getPaddingRight() : 0;
        final int topBarPadBottom = topBar != null ? topBar.getPaddingBottom() : 0;

        final int bottomNavPadLeft = bottomNavBar != null ? bottomNavBar.getPaddingLeft() : 0;
        final int bottomNavPadTop = bottomNavBar != null ? bottomNavBar.getPaddingTop() : 0;
        final int bottomNavPadRight = bottomNavBar != null ? bottomNavBar.getPaddingRight() : 0;
        final int bottomNavPadBottom = bottomNavBar != null ? bottomNavBar.getPaddingBottom() : 0;

        final int railPadLeft = sideNavRail != null ? sideNavRail.getPaddingLeft() : 0;
        final int railPadTop = sideNavRail != null ? sideNavRail.getPaddingTop() : 0;
        final int railPadRight = sideNavRail != null ? sideNavRail.getPaddingRight() : 0;
        final int railPadBottom = sideNavRail != null ? sideNavRail.getPaddingBottom() : 0;

        final int pagePadLeft = pageContainer != null ? pageContainer.getPaddingLeft() : 0;
        final int pagePadTop = pageContainer != null ? pageContainer.getPaddingTop() : 0;
        final int pagePadRight = pageContainer != null ? pageContainer.getPaddingRight() : 0;
        final int pagePadBottom = pageContainer != null ? pageContainer.getPaddingBottom() : 0;

        final int themePadLeft = sheetThemeCard != null ? sheetThemeCard.getPaddingLeft() : 0;
        final int themePadTop = sheetThemeCard != null ? sheetThemeCard.getPaddingTop() : 0;
        final int themePadRight = sheetThemeCard != null ? sheetThemeCard.getPaddingRight() : 0;
        final int themePadBottom = sheetThemeCard != null ? sheetThemeCard.getPaddingBottom() : 0;

        final int settingsPadLeft = sheetSettingsCard != null ? sheetSettingsCard.getPaddingLeft() : 0;
        final int settingsPadTop = sheetSettingsCard != null ? sheetSettingsCard.getPaddingTop() : 0;
        final int settingsPadRight = sheetSettingsCard != null ? sheetSettingsCard.getPaddingRight() : 0;
        final int settingsPadBottom = sheetSettingsCard != null ? sheetSettingsCard.getPaddingBottom() : 0;

        View target = rootContainer.getRootView() != null ? rootContainer.getRootView() : rootContainer;
        ViewCompat.setOnApplyWindowInsetsListener(target, (v, windowInsets) -> {
            Insets safe = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()
            );
            Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());

            boolean isLandscape = activity.getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            boolean railVisible = sideNavRail != null && sideNavRail.getVisibility() == View.VISIBLE;

            if (isLandscape) {
                if (railVisible) {
                    sideNavRail.setPadding(
                            railPadLeft + safe.left,
                            railPadTop + safe.top,
                            railPadRight,
                            railPadBottom + safe.bottom
                    );
                }
                if (topBar != null) {
                    topBar.setPadding(
                            topBarPadLeft + (railVisible ? 0 : safe.left),
                            topBarPadTop + safe.top,
                            topBarPadRight + safe.right,
                            topBarPadBottom
                    );
                }
                if (pageContainer != null) {
                    boolean topBarHidden = topBar == null || topBar.getVisibility() != View.VISIBLE;
                    pageContainer.setPadding(
                            pagePadLeft + (railVisible ? 0 : safe.left),
                            pagePadTop + (topBarHidden ? safe.top : 0),
                            pagePadRight + safe.right,
                            pagePadBottom + safe.bottom
                    );
                }
            } else {
                if (topBar != null) {
                    topBar.setPadding(
                            topBarPadLeft + safe.left,
                            topBarPadTop + safe.top,
                            topBarPadRight + safe.right,
                            topBarPadBottom
                    );
                }
                if (bottomNavBar != null) {
                    bottomNavBar.setPadding(
                            bottomNavPadLeft + safe.left,
                            bottomNavPadTop,
                            bottomNavPadRight + safe.right,
                            bottomNavPadBottom + safe.bottom
                    );
                }
                if (pageContainer != null) {
                    boolean topBarHidden = topBar == null || topBar.getVisibility() != View.VISIBLE;
                    boolean navHidden = bottomNavBar == null || bottomNavBar.getVisibility() != View.VISIBLE;
                    pageContainer.setPadding(
                            pagePadLeft + safe.left,
                            pagePadTop + (topBarHidden ? safe.top : 0),
                            pagePadRight + safe.right,
                            pagePadBottom + (navHidden ? safe.bottom : 0)
                    );
                }
            }

            if (sheetThemeCard != null) {
                sheetThemeCard.setPadding(
                        themePadLeft + safe.left,
                        themePadTop,
                        themePadRight + safe.right,
                        themePadBottom + safe.bottom
                );
            }
            if (sheetSettingsCard != null) {
                int bottom = Math.max(safe.bottom, ime.bottom);
                sheetSettingsCard.setPadding(
                        settingsPadLeft + safe.left,
                        settingsPadTop,
                        settingsPadRight + safe.right,
                        settingsPadBottom + bottom
                );
            }

            return windowInsets;
        });

        ViewCompat.requestApplyInsets(target);
    }
}
