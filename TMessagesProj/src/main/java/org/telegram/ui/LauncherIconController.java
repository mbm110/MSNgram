package org.telegram.ui;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Build;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;

public class LauncherIconController {
    // Removed icons whose aliases stay in the manifest (showing the default icon) for migration.
    private static final String[] REMOVED_ICON_KEYS = {"NeonIcon", "PremiumIcon"};

    public static void tryFixLauncherIconIfNeeded() {
        if (migrateRemovedIcons()) {
            return;
        }
        for (LauncherIcon icon : LauncherIcon.values()) {
            if (isEnabled(icon)) {
                return;
            }
        }

        setIcon(LauncherIcon.BLUE);
    }

    private static boolean migrateRemovedIcons() {
        Context ctx = ApplicationLoader.applicationContext;
        PackageManager pm = ctx.getPackageManager();
        boolean migrated = false;
        for (String key : REMOVED_ICON_KEYS) {
            ComponentName component = new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key);
            if (pm.getComponentEnabledSetting(component) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                continue;
            }
            if (!migrated) {
                // Enable the default icon before disabling the old alias so a launcher entry always exists.
                setIcon(LauncherIcon.DEFAULT);
                migrated = true;
            }
            pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        }
        return migrated;
    }

    private static boolean migrateRemovedIcons() {
        Context ctx = ApplicationLoader.applicationContext;
        PackageManager pm = ctx.getPackageManager();
        boolean migrated = false;
        for (String key : REMOVED_ICON_KEYS) {
            ComponentName component = new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key);
            if (pm.getComponentEnabledSetting(component) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                continue;
            }
            if (!migrated) {
                // Enable the default icon before disabling the old alias so a launcher entry always exists.
                setIcon(LauncherIcon.DEFAULT);
                migrated = true;
            }
            pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        }
        return migrated;
    }

    private static boolean migrateRemovedIcons() {
        Context ctx = ApplicationLoader.applicationContext;
        PackageManager pm = ctx.getPackageManager();
        boolean migrated = false;
        for (String key : REMOVED_ICON_KEYS) {
            ComponentName component = new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key);
            if (pm.getComponentEnabledSetting(component) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                continue;
            }
            if (!migrated) {
                // Enable the default icon before disabling the old alias so a launcher entry always exists.
                setIcon(LauncherIcon.DEFAULT);
                migrated = true;
            }
            pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        }
        return migrated;
    }

    private static boolean migrateRemovedIcons() {
        Context ctx = ApplicationLoader.applicationContext;
        PackageManager pm = ctx.getPackageManager();
        boolean migrated = false;
        for (String key : REMOVED_ICON_KEYS) {
            ComponentName component = new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key);
            if (pm.getComponentEnabledSetting(component) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                continue;
            }
            if (!migrated) {
                // Enable the default icon before disabling the old alias so a launcher entry always exists.
                setIcon(LauncherIcon.DEFAULT);
                migrated = true;
            }
            pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        }
        return migrated;
    }

    public static boolean isEnabled(LauncherIcon icon) {
        Context ctx = ApplicationLoader.applicationContext;
        int i = ctx.getPackageManager().getComponentEnabledSetting(icon.getComponentName(ctx));
        return i == PackageManager.COMPONENT_ENABLED_STATE_ENABLED || i == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && icon == LauncherIcon.BLUE;
    }

    public static void setIcon(LauncherIcon icon) {
        Context ctx = ApplicationLoader.applicationContext;
        PackageManager pm = ctx.getPackageManager();
        for (LauncherIcon i : LauncherIcon.values()) {
            pm.setComponentEnabledSetting(i.getComponentName(ctx), i == icon ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED :
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        }
        applySplashTheme(icon);
    }

    private static final String SPLASH_THEME_VERSION_KEY = "splashThemeAppliedVersion";

    public static LauncherIcon getCurrentIcon() {
        for (LauncherIcon icon : LauncherIcon.values()) {
            if (isEnabled(icon)) {
                return icon;
            }
        }
        return LauncherIcon.DEFAULT;
    }

    /**
     * The system persists the splash theme by name, so it only needs to be re-applied
     * after install or update (theme names may change between builds).
     */
    public static void applySplashThemeIfNeeded(LaunchActivity activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        SharedPreferences preferences = MessagesController.getGlobalMainSettings();
        if (preferences.getInt(SPLASH_THEME_VERSION_KEY, 0) == BuildVars.BUILD_VERSION) return;
        if (setSplashTheme(activity, getCurrentIcon())) {
            preferences.edit().putInt(SPLASH_THEME_VERSION_KEY, BuildVars.BUILD_VERSION).apply();
        }
    }

    private static void applySplashTheme(LauncherIcon icon) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        SharedPreferences preferences = MessagesController.getGlobalMainSettings();
        if (setSplashTheme(LaunchActivity.instance, icon)) {
            preferences.edit().putInt(SPLASH_THEME_VERSION_KEY, BuildVars.BUILD_VERSION).apply();
        } else {
            // Retry from LaunchActivity on next start.
            preferences.edit().remove(SPLASH_THEME_VERSION_KEY).apply();
        }
    }

    private static boolean setSplashTheme(LaunchActivity activity, LauncherIcon icon) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || activity == null) return false;
        try {
            activity.getSplashScreen().setSplashScreenTheme(icon.splashTheme);
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    public enum LauncherIcon {
        DEFAULT("DefaultIcon", R.drawable.msngram_default_background, R.drawable.msngram_default_foreground, R.string.AppIconDefault),
        GOOGLE("GoogleIcon", R.drawable.msngram_google_background, R.drawable.msngram_google_foreground, R.string.AppIconGoogle),
        COLORFUL("ColorfulIcon", R.drawable.msngram_colorful_background, R.drawable.msngram_colorful_foreground, R.string.AppIconColorful),
        DARKGREEN("DarkGreenIcon", R.drawable.msngram_darkgreen_background, R.drawable.msngram_darkgreen_foreground, R.string.AppIconDarkGreen),
        NEON("NeonIcon", R.drawable.msngram_neon_background, R.drawable.msngram_neon_foreground, R.string.AppIconNeon),
        NIELLO("NielloIcon", R.drawable.msngram_niello_background, R.drawable.msngram_niello_foreground, R.string.AppIconNiello),
        BLUE("BlueIcon", R.drawable.msngram_blue_background, R.drawable.msngram_blue_foreground, R.string.AppIconBlue),
        DARKBLUE("DarkBlueIcon", R.drawable.msngram_darkblue_background, R.drawable.msngram_darkblue_foreground, R.string.AppIconDarkBlue),
        BLURBLUE("BlurBlueIcon", R.drawable.msngram_blurblue_background, R.drawable.msngram_blurblue_foreground, R.string.AppIconBlurBlue),
        TELEGRAM("TelegramIcon", R.drawable.msngram_telegram_background, R.drawable.msngram_telegram_foreground, R.string.AppIconTelegramOriginal),
        VINTAGE("VintageIcon", R.drawable.msngram_vintage_background, R.drawable.msngram_vintage_foreground, R.string.AppIconVintage),
        AQUA("AquaIcon", R.drawable.msngram_aqua_background, R.drawable.msngram_aqua_foreground, R.string.AppIconAqua),
        PREMIUM("PremiumIcon", R.drawable.msngram_premium_background, R.drawable.msngram_premium_foreground, R.string.AppIconPremium),
        TURBO("TurboIcon", R.drawable.msngram_turbo_background, R.drawable.msngram_turbo_foreground, R.string.AppIconTurbo),
        NOX("NoxIcon", R.drawable.msngram_nox_background, R.drawable.msngram_nox_foreground, R.string.AppIconNox);

        public final String key;
        public final int background;
        public final int foreground;
        public final int title;
        public final boolean premium;
        public final int splashTheme;

        private ComponentName componentName;

        public ComponentName getComponentName(Context ctx) {
            if (componentName == null) {
                componentName = new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key);
            }
            return componentName;
        }

        LauncherIcon(String key, int background, int foreground, int title, int splashTheme) {
            this(key, background, foreground, title, false, splashTheme);
        }

        LauncherIcon(String key, int background, int foreground, int title, boolean premium, int splashTheme) {
            this.key = key;
            this.background = background;
            this.foreground = foreground;
            this.title = title;
            this.premium = premium;
        }

        public boolean isNekoX() {
            // Every MSNgram choice uses an adaptive background and folded-M layer.
            return false;
        }
    }
}
