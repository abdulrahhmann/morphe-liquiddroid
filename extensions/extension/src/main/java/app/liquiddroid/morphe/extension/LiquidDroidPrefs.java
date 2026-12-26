package app.liquiddroid.morphe.extension;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;

/**
 * Persistent settings matching LiquidDroid's GlassSettings, Material, Appearance, and Quality models.
 * Reads patch-time defaults injected via AndroidManifest.xml meta-data on first launch.
 */
final class LiquidDroidPrefs {

    enum Recipe {
        REGULAR("Regular"),
        CLEAR("Clear"),
        PANEL("Panel"),
        FROSTED("Frosted"),
        REDUCED("Reduced");

        final String label;

        Recipe(String label) {
            this.label = label;
        }

        static Recipe fromString(String value) {
            if (value == null) return REGULAR;
            for (Recipe r : values()) {
                if (r.name().equalsIgnoreCase(value) || r.label.equalsIgnoreCase(value)) {
                    return r;
                }
            }
            return REGULAR;
        }
    }

    enum Appearance {
        SYSTEM("System"),
        LIGHT("Light"),
        DARK("Dark");

        final String label;

        Appearance(String label) {
            this.label = label;
        }

        static Appearance fromString(String value) {
            if (value == null) return SYSTEM;
            for (Appearance a : values()) {
                if (a.name().equalsIgnoreCase(value) || a.label.equalsIgnoreCase(value)) {
                    return a;
                }
            }
            return SYSTEM;
        }
    }

    enum QualityMode {
        AUTOMATIC("Automatic"),
        FULL("Full"),
        BALANCED("Balanced"),
        FROSTED("Frosted");

        final String label;

        QualityMode(String label) {
            this.label = label;
        }

        static QualityMode fromString(String value) {
            if (value == null) return AUTOMATIC;
            for (QualityMode q : values()) {
                if (q.name().equalsIgnoreCase(value) || q.label.equalsIgnoreCase(value)) {
                    return q;
                }
            }
            return AUTOMATIC;
        }
    }

    enum Backdrop {
        LIVE("Live App"),
        WALLPAPER("Wallpaper"),
        RIBBON("Ribbon"),
        PEARL("Pearl"),
        COAST("Coast");

        final String label;

        Backdrop(String label) {
            this.label = label;
        }

        static Backdrop fromString(String value) {
            if (value == null) return LIVE;
            for (Backdrop b : values()) {
                if (b.name().equalsIgnoreCase(value) || b.label.equalsIgnoreCase(value)) {
                    return b;
                }
            }
            return LIVE;
        }
    }

    private static final String PREFS_NAME = "liquiddroid_morphe_prefs";
    private static final String KEY_SCHEMA_VERSION = "schema_version";
    private static final int CURRENT_SCHEMA_VERSION = 2;
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_RECIPE = "recipe";
    private static final String KEY_BACKDROP = "backdrop";
    private static final String KEY_APPEARANCE = "appearance";
    private static final String KEY_QUALITY = "quality";
    private static final String KEY_REFRACTION = "refraction";
    private static final String KEY_ADAPTIVE_COLOR = "adaptive_color";
    private static final String KEY_DIFFUSION = "diffusion";
    private static final String KEY_CONTACT_LIGHT = "contact_light";
    private static final String KEY_HAPTICS = "haptics";
    private static final String KEY_GLASS_LIST_ROWS = "glass_list_rows";
    private static final String KEY_SHOW_MIXER_PILL = "show_mixer_pill";
    private static final String KEY_SHOW_FPS = "show_fps";

    private static final String META_RECIPE = "liquiddroid.default_recipe";
    private static final String META_QUALITY = "liquiddroid.default_quality";
    private static final String META_REFRACTION = "liquiddroid.default_refraction";
    private static final String META_SHOW_MIXER = "liquiddroid.show_mixer_pill";
    private static final String META_SHOW_FPS = "liquiddroid.show_fps";

    private LiquidDroidPrefs() {
    }

    private static SharedPreferences prefs(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (sp.getInt(KEY_SCHEMA_VERSION, 0) < CURRENT_SCHEMA_VERSION) {
            seedFromManifest(app, sp);
        }
        return sp;
    }

    private static void seedFromManifest(Context appContext, SharedPreferences sp) {
        String recipe = Recipe.REGULAR.name();
        String quality = QualityMode.FULL.name();
        boolean refraction = true;
        boolean showMixer = true;
        boolean showFps = false;

        try {
            ApplicationInfo info = appContext.getPackageManager()
                    .getApplicationInfo(appContext.getPackageName(), PackageManager.GET_META_DATA);
            Bundle meta = info.metaData;
            if (meta != null) {
                if (meta.containsKey(META_RECIPE)) {
                    recipe = Recipe.fromString(meta.getString(META_RECIPE)).name();
                }
                if (meta.containsKey(META_QUALITY)) {
                    QualityMode parsed = QualityMode.fromString(meta.getString(META_QUALITY));
                    // Map legacy "Automatic" manifest default to FULL so optical refraction stays crisp.
                    quality = (parsed == QualityMode.AUTOMATIC ? QualityMode.FULL : parsed).name();
                }
                if (meta.containsKey(META_REFRACTION)) {
                    refraction = parseMetaBoolean(meta, META_REFRACTION, true);
                }
                if (meta.containsKey(META_SHOW_MIXER)) {
                    showMixer = parseMetaBoolean(meta, META_SHOW_MIXER, true);
                }
                if (meta.containsKey(META_SHOW_FPS)) {
                    showFps = parseMetaBoolean(meta, META_SHOW_FPS, false);
                }
            }
        } catch (Throwable ignored) {
        }

        sp.edit()
                .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
                .putBoolean(KEY_ENABLED, true)
                .putString(KEY_RECIPE, recipe)
                .putString(KEY_BACKDROP, Backdrop.LIVE.name())
                .putString(KEY_APPEARANCE, Appearance.SYSTEM.name())
                .putString(KEY_QUALITY, quality)
                .putBoolean(KEY_REFRACTION, refraction)
                .putBoolean(KEY_ADAPTIVE_COLOR, true)
                .putFloat(KEY_DIFFUSION, 0.55f)
                .putBoolean(KEY_CONTACT_LIGHT, true)
                .putBoolean(KEY_HAPTICS, true)
                .putBoolean(KEY_GLASS_LIST_ROWS, false)
                .putBoolean(KEY_SHOW_MIXER_PILL, showMixer)
                .putBoolean(KEY_SHOW_FPS, showFps)
                .apply();
    }

    private static boolean parseMetaBoolean(Bundle meta, String key, boolean fallback) {
        Object raw = meta.get(key);
        if (raw instanceof Boolean) {
            return (Boolean) raw;
        }
        if (raw instanceof String) {
            return Boolean.parseBoolean(((String) raw).trim());
        }
        return fallback;
    }

    static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, true);
    }

    static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    static Recipe getRecipe(Context context) {
        return Recipe.fromString(prefs(context).getString(KEY_RECIPE, Recipe.REGULAR.name()));
    }

    static void setRecipe(Context context, Recipe recipe) {
        prefs(context).edit().putString(KEY_RECIPE, recipe.name()).apply();
    }

    static Backdrop getBackdrop(Context context) {
        return Backdrop.fromString(prefs(context).getString(KEY_BACKDROP, Backdrop.LIVE.name()));
    }

    static void setBackdrop(Context context, Backdrop backdrop) {
        prefs(context).edit().putString(KEY_BACKDROP, backdrop.name()).apply();
    }

    static Appearance getAppearance(Context context) {
        return Appearance.fromString(prefs(context).getString(KEY_APPEARANCE, Appearance.SYSTEM.name()));
    }

    static void setAppearance(Context context, Appearance appearance) {
        prefs(context).edit().putString(KEY_APPEARANCE, appearance.name()).apply();
    }

    static boolean isDarkMode(Context context) {
        Appearance appearance = getAppearance(context);
        if (appearance == Appearance.DARK) return true;
        if (appearance == Appearance.LIGHT) return false;
        int night = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return night == Configuration.UI_MODE_NIGHT_YES;
    }

    static QualityMode getQualityMode(Context context) {
        return QualityMode.fromString(prefs(context).getString(KEY_QUALITY, QualityMode.FULL.name()));
    }

    static void setQualityMode(Context context, QualityMode quality) {
        prefs(context).edit().putString(KEY_QUALITY, quality.name()).apply();
    }

    static boolean isGlassListRowsEnabled(Context context) {
        return prefs(context).getBoolean(KEY_GLASS_LIST_ROWS, false);
    }

    static void setGlassListRowsEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_GLASS_LIST_ROWS, enabled).apply();
    }

    static boolean isRefractionEnabled(Context context) {
        return prefs(context).getBoolean(KEY_REFRACTION, true);
    }

    static void setRefractionEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_REFRACTION, enabled).apply();
    }

    static boolean isAdaptiveColorEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ADAPTIVE_COLOR, true);
    }

    static void setAdaptiveColorEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ADAPTIVE_COLOR, enabled).apply();
    }

    static float getDiffusion(Context context) {
        float v = prefs(context).getFloat(KEY_DIFFUSION, 0.5f);
        return Math.max(0f, Math.min(1f, v));
    }

    static void setDiffusion(Context context, float diffusion) {
        prefs(context).edit().putFloat(KEY_DIFFUSION, Math.max(0f, Math.min(1f, diffusion))).apply();
    }

    static boolean isContactLightEnabled(Context context) {
        return prefs(context).getBoolean(KEY_CONTACT_LIGHT, true);
    }

    static void setContactLightEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_CONTACT_LIGHT, enabled).apply();
    }

    static boolean isHapticsEnabled(Context context) {
        return prefs(context).getBoolean(KEY_HAPTICS, true);
    }

    static void setHapticsEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_HAPTICS, enabled).apply();
    }

    static boolean isShowMixerPill(Context context) {
        return prefs(context).getBoolean(KEY_SHOW_MIXER_PILL, true);
    }

    static void setShowMixerPill(Context context, boolean show) {
        prefs(context).edit().putBoolean(KEY_SHOW_MIXER_PILL, show).apply();
    }

    static boolean isShowFps(Context context) {
        return prefs(context).getBoolean(KEY_SHOW_FPS, false);
    }

    static void setShowFps(Context context, boolean show) {
        prefs(context).edit().putBoolean(KEY_SHOW_FPS, show).apply();
    }

    /**
     * Checks system reduced-transparency / power-save / high-contrast preferences,
     * mirroring LiquidDroid's SystemTransparency.kt behavior.
     */
    static boolean isSystemReducedTransparency(Context context) {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                int blurDisabled = Settings.Global.getInt(
                        context.getContentResolver(), "disable_window_blurs", 0);
                if (blurDisabled != 0) {
                    return true;
                }
            }
            int reduceTransparency = Settings.Secure.getInt(
                    context.getContentResolver(), "accessibility_reduce_transparency", 0);
            if (reduceTransparency != 0) {
                return true;
            }
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isPowerSaveMode()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    static boolean isSystemReducedMotion(Context context) {
        try {
            float scale = Settings.Global.getFloat(
                    context.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            return scale <= 0.01f;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void resetDefaults(Context context) {
        SharedPreferences sp = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        sp.edit().clear().apply();
        seedFromManifest(context.getApplicationContext(), sp);
    }
}
