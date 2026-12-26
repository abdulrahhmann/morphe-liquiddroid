package app.liquiddroid.morphe.extension;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.PopupWindow;
import android.widget.TextView;

import java.util.Locale;

/**
 * Port of LiquidDroid's non-interactive FPS diagnostic readout (Settings -> Show FPS).
 * Uses a separate, non-touchable PopupWindow so its own updates never inflate the
 * host window's OnFrameMetricsAvailableListener counts. Updates every 500 ms.
 */
final class LiquidFpsOverlay {

    private static final long WINDOW_MS = 500L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PopupWindow popup;
    private TextView readout;
    private int frameCount = 0;
    private long windowStartNs = 0L;
    private String tierLabel = "BALANCED";
    private boolean running = false;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running || readout == null) {
                return;
            }
            long now = System.nanoTime();
            long elapsedNs = now - windowStartNs;
            int frames = frameCount;
            frameCount = 0;
            windowStartNs = now;

            if (frames <= 0 || elapsedNs <= 0L) {
                readout.setText("FPS idle · " + tierLabel);
            } else {
                double fps = (frames * 1_000_000_000.0) / elapsedNs;
                readout.setText(String.format(Locale.US, "%.0f FPS · %s", fps, tierLabel));
            }
            handler.postDelayed(this, WINDOW_MS);
        }
    };

    void recordFrame(long nowNs) {
        if (!running) return;
        if (windowStartNs == 0L) {
            windowStartNs = nowNs;
        }
        frameCount++;
    }

    void setTier(AdaptiveQualityController.Tier tier) {
        if (tier != null) {
            tierLabel = tier.name();
        }
    }

    void show(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (running && popup != null && popup.isShowing()) {
            return;
        }
        View anchor = activity.getWindow() != null ? activity.getWindow().peekDecorView() : null;
        if (anchor == null || anchor.getWindowToken() == null) {
            return;
        }

        float density = activity.getResources().getDisplayMetrics().density;
        TextView tv = new TextView(activity);
        tv.setText("FPS idle · " + tierLabel);
        tv.setTextColor(Color.argb(245, 250, 251, 255));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        int padH = Math.round(10 * density);
        int padV = Math.round(4 * density);
        tv.setPadding(padH, padV, padH, padV);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(185, 18, 20, 26));
        bg.setCornerRadius(14 * density);
        bg.setStroke(Math.max(1, Math.round(0.8f * density)), Color.argb(95, 255, 255, 255));
        tv.setBackground(bg);

        PopupWindow pw = new PopupWindow(
                tv,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                false);
        pw.setTouchable(false);
        pw.setFocusable(false);
        pw.setOutsideTouchable(false);
        pw.setClippingEnabled(false);

        try {
            int topInset = Math.round(38 * density);
            int rightInset = Math.round(14 * density);
            pw.showAtLocation(anchor, Gravity.TOP | Gravity.END, rightInset, topInset);
            popup = pw;
            readout = tv;
            frameCount = 0;
            windowStartNs = System.nanoTime();
            running = true;
            handler.removeCallbacks(tick);
            handler.postDelayed(tick, WINDOW_MS);
        } catch (Throwable ignored) {
            dismiss();
        }
    }

    void dismiss() {
        running = false;
        handler.removeCallbacks(tick);
        if (popup != null) {
            try {
                if (popup.isShowing()) {
                    popup.dismiss();
                }
            } catch (Throwable ignored) {
            }
        }
        popup = null;
        readout = null;
    }
}
