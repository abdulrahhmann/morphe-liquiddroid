package app.liquiddroid.morphe.extension;

import android.app.Activity;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.FrameMetrics;
import android.view.Window;

/**
 * Direct port of LiquidDroid's AdaptiveQuality controller (library/glass/src/quality.rs).
 *
 * Observes Android Window.OnFrameMetricsAvailableListener:
 * - Ignores first 6 warmup frames.
 * - Maintains 24-frame sliding bitmasks for frames > 90% budget (high) and < 55% budget (comfortable).
 * - Steps down (Full -> Balanced -> Frosted) if >= 6 of the last 24 frames exceed 90% of budget.
 * - Promotes back up after 2,000 ms cooldown + 3,000 ms sustained headroom (<= 1 high, >= 21 comfortable).
 * - Also forwards frame timestamps to LiquidFpsOverlay when enabled.
 */
final class AdaptiveQualityController {

    enum Tier {
        FROSTED,
        BALANCED,
        FULL
    }

    interface Listener {
        void onEffectiveTierChanged(Tier newTier);
        void onFrameDrawn(long nowNanos);
    }

    private static final int SAMPLES_MASK = (1 << 24) - 1;
    private static final double COOLDOWN_MS = 2_000.0;
    private static final double RECOVERY_MS = 3_000.0;

    private Tier level = Tier.FULL;
    private int warmup = 10;
    private int highMask = 0;
    private int comfortableMask = 0;
    private double healthyMs = 0.0;
    private double cooldownMs = 0.0;
    private double lastRefreshHz = 0.0;

    private Window attachedWindow;
    private Window.OnFrameMetricsAvailableListener metricsListener;

    Tier currentTier() {
        return level;
    }

    Tier effectiveTier(LiquidDroidPrefs.QualityMode mode) {
        if (mode == LiquidDroidPrefs.QualityMode.FULL) return Tier.FULL;
        if (mode == LiquidDroidPrefs.QualityMode.BALANCED) return Tier.BALANCED;
        if (mode == LiquidDroidPrefs.QualityMode.FROSTED) return Tier.FROSTED;
        return level;
    }

    void attach(Activity activity, Handler mainHandler, Listener listener) {
        detach();
        if (activity == null || Build.VERSION.SDK_INT < 24) {
            return;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        attachedWindow = window;
        metricsListener = (w, frameMetrics, dropCountSinceLastInvocation) -> {
            try {
                // Measure CPU layout + draw time (analogous to LiquidDroid's update_ms + encode_ms),
                // NOT TOTAL_DURATION which includes VSync wait / GPU queue latency on modern displays.
                long layoutNs = Math.max(0L, frameMetrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION));
                long drawNs = Math.max(0L, frameMetrics.getMetric(FrameMetrics.DRAW_DURATION));
                long cpuNs = layoutNs + drawNs;
                if (cpuNs <= 0L) {
                    return;
                }
                double workMs = cpuNs / 1_000_000.0;
                double refresh = queryRefreshRate(activity);
                Tier before = level;
                sample(refresh, workMs);
                if (listener != null) {
                    listener.onFrameDrawn(System.nanoTime());
                    if (level != before) {
                        listener.onEffectiveTierChanged(level);
                    }
                }
            } catch (Throwable ignored) {
            }
        };
        try {
            window.addOnFrameMetricsAvailableListener(
                    metricsListener,
                    mainHandler != null ? mainHandler : new Handler(Looper.getMainLooper()));
        } catch (Throwable ignored) {
            metricsListener = null;
            attachedWindow = null;
        }
    }

    void detach() {
        if (attachedWindow != null && metricsListener != null && Build.VERSION.SDK_INT >= 24) {
            try {
                attachedWindow.removeOnFrameMetricsAvailableListener(metricsListener);
            } catch (Throwable ignored) {
            }
        }
        attachedWindow = null;
        metricsListener = null;
    }

    void sample(double refreshHz, double workMs) {
        if (refreshHz < 20.0 || refreshHz > 500.0 || !Double.isFinite(workMs) || workMs < 0.0) {
            return;
        }
        if (Math.abs(refreshHz - lastRefreshHz) > 1.0) {
            lastRefreshHz = refreshHz;
            comfortableMask = 0;
            healthyMs = 0.0;
        }
        if (warmup > 0) {
            warmup--;
            return;
        }

        double budgetMs = 1000.0 / refreshHz;
        highMask = ((highMask << 1) | (workMs > budgetMs * 0.9 ? 1 : 0)) & SAMPLES_MASK;
        comfortableMask = ((comfortableMask << 1) | (workMs < budgetMs * 0.55 ? 1 : 0)) & SAMPLES_MASK;

        int highCount = Integer.bitCount(highMask);
        int comfortableCount = Integer.bitCount(comfortableMask);

        if (highCount >= 6) {
            level = (level == Tier.FULL) ? Tier.BALANCED : Tier.FROSTED;
            highMask = 0;
            comfortableMask = 0;
            cooldownMs = COOLDOWN_MS;
            healthyMs = 0.0;
        } else if (cooldownMs > 0.0) {
            cooldownMs = Math.max(0.0, cooldownMs - budgetMs);
        } else if (level != Tier.FULL && highCount <= 1 && comfortableCount >= 21) {
            healthyMs += budgetMs;
            if (healthyMs >= RECOVERY_MS) {
                level = (level == Tier.FROSTED) ? Tier.BALANCED : Tier.FULL;
                healthyMs = 0.0;
                comfortableMask = 0;
            }
        } else {
            healthyMs = 0.0;
        }
    }

    private static double queryRefreshRate(Activity activity) {
        try {
            Display display = null;
            if (Build.VERSION.SDK_INT >= 30) {
                display = activity.getDisplay();
            }
            if (display == null && activity.getWindowManager() != null) {
                //noinspection deprecation
                display = activity.getWindowManager().getDefaultDisplay();
            }
            if (display != null) {
                float hz = display.getRefreshRate();
                if (hz >= 20f && hz <= 500f) {
                    return hz;
                }
            }
        } catch (Throwable ignored) {
        }
        return 60.0;
    }
}
