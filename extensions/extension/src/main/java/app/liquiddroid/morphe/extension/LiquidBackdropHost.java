package app.liquiddroid.morphe.extension;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Matrix;
import android.graphics.Shader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.View;
import android.view.Window;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Crash-free live window backdrop sampler using Android's PixelCopy API (API 26+).
 *
 * Unlike calling root.draw(RecordingCanvas) inside a child View's draw() pass (which causes
 * cyclic RenderNode graphs and native libhwui aborts), PixelCopy asynchronously reads the
 * already-composited Window surface onto a background thread into a compact downsampled Bitmap,
 * applies a fast StackBlur scaled by LiquidDroid's diffusion setting, and exposes a screen-space
 * aligned BitmapShader for LiquidLensShader (AGSL) and Canvas fallbacks.
 */
final class LiquidBackdropHost {

    /**
     * LiquidDroid's GlassSample downsampled grid calculation from RuneBackdrop.kt.
     */
    static final class GlassSampleGrid {
        final float step;
        final float blurGrid;
        final int padGrid;
        final int sampleWidth;
        final int sampleHeight;
        final float extentWidth;
        final float extentHeight;

        GlassSampleGrid(int widthPx, int heightPx, float blurPx) {
            if (blurPx >= 24f) {
                step = 3f;
            } else if (blurPx >= 8f) {
                step = 2f;
            } else {
                step = 1f;
            }
            blurGrid = blurPx / step;
            padGrid = Math.max(2, (int) Math.ceil(blurGrid * 1.5f));
            extentWidth = widthPx / step;
            extentHeight = heightPx / step;
            sampleWidth = Math.max(4, (int) Math.ceil(extentWidth) + 2 * padGrid);
            sampleHeight = Math.max(4, (int) Math.ceil(extentHeight) + 2 * padGrid);
        }
    }

    private static final int DOWNSAMPLE_DIVISOR = 6;
    private static final int MIN_SAMPLE_DIM = 32;
    private static final int MAX_SAMPLE_DIM = 240;
    private static final long MIN_CAPTURE_INTERVAL_MS = 180L;

    private static volatile Handler bgHandler;
    private static final Object BG_LOCK = new Object();

    private final WeakReference<Activity> activityRef;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean copyInFlight = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);

    private volatile BitmapShader currentShader;
    private volatile int capturedWindowW = 0;
    private volatile int capturedWindowH = 0;
    private volatile float lastBlurRadius = -1f;
    private long lastRequestMs = 0L;
    private boolean pendingCapture = false;

    private Bitmap scratchCopy;
    private Bitmap blurredCopy;

    private final Runnable onBackdropUpdated;

    LiquidBackdropHost(Activity activity, Runnable onBackdropUpdated) {
        this.activityRef = new WeakReference<>(activity);
        this.onBackdropUpdated = onBackdropUpdated;
    }

    private static Handler getBackgroundHandler() {
        Handler h = bgHandler;
        if (h != null) {
            return h;
        }
        synchronized (BG_LOCK) {
            if (bgHandler == null) {
                HandlerThread thread = new HandlerThread("LiquidDroidBackdrop");
                thread.setDaemon(true);
                thread.start();
                bgHandler = new Handler(thread.getLooper());
            }
            return bgHandler;
        }
    }

    BitmapShader getShader() {
        return currentShader;
    }

    int getWindowWidth() {
        return capturedWindowW;
    }

    int getWindowHeight() {
        return capturedWindowH;
    }

    void requestCapture(float diffusion, boolean force) {
        if (released.get() || Build.VERSION.SDK_INT < 26) {
            return;
        }
        Activity activity = activityRef.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        View decor = window.peekDecorView();
        if (decor == null || !decor.isAttachedToWindow()) {
            return;
        }
        int winW = decor.getWidth();
        int winH = decor.getHeight();
        if (winW < MIN_SAMPLE_DIM || winH < MIN_SAMPLE_DIM) {
            return;
        }

        long now = SystemClock.uptimeMillis();
        if (!force && (now - lastRequestMs) < MIN_CAPTURE_INTERVAL_MS) {
            return;
        }
        if (!copyInFlight.compareAndSet(false, true)) {
            pendingCapture = true;
            return;
        }

        lastRequestMs = now;
        final int targetW = clamp(winW / DOWNSAMPLE_DIVISOR, MIN_SAMPLE_DIM, MAX_SAMPLE_DIM);
        final int targetH = clamp(winH / DOWNSAMPLE_DIVISOR, MIN_SAMPLE_DIM, MAX_SAMPLE_DIM);
        final int blurRad = clamp(Math.round(2f + diffusion * 10f), 1, 14);

        try {
            if (scratchCopy == null || scratchCopy.isRecycled()
                    || scratchCopy.getWidth() != targetW || scratchCopy.getHeight() != targetH) {
                scratchCopy = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
            }
            final Bitmap copyTarget = scratchCopy;
            PixelCopy.request(window, copyTarget, copyResult -> {
                try {
                    if (released.get() || copyResult != PixelCopy.SUCCESS || copyTarget.isRecycled()) {
                        return;
                    }
                    Bitmap blurred = blurBitmapInPlaceCopy(copyTarget, blurRad);
                    if (blurred == null || blurred.isRecycled()) {
                        return;
                    }
                    BitmapShader shader = new BitmapShader(blurred, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    Matrix matrix = new Matrix();
                    matrix.setScale((float) winW / blurred.getWidth(), (float) winH / blurred.getHeight());
                    shader.setLocalMatrix(matrix);

                    blurredCopy = blurred;
                    capturedWindowW = winW;
                    capturedWindowH = winH;
                    lastBlurRadius = blurRad;
                    currentShader = shader;

                    if (onBackdropUpdated != null && !released.get()) {
                        mainHandler.post(onBackdropUpdated);
                    }
                } catch (Throwable ignored) {
                } finally {
                    copyInFlight.set(false);
                    if (pendingCapture && !released.get()) {
                        pendingCapture = false;
                        mainHandler.postDelayed(() -> requestCapture(diffusion, false), MIN_CAPTURE_INTERVAL_MS);
                    }
                }
            }, getBackgroundHandler());
        } catch (Throwable ignored) {
            // Window surface may not be ready yet (or FLAG_SECURE); fail silently and retry on next layout.
            copyInFlight.set(false);
        }
    }

    void release() {
        released.set(true);
        currentShader = null;
        scratchCopy = null;
        blurredCopy = null;
    }

    /**
     * Fast separable box-blur approximation of Gaussian blur (2 passes) on the tiny downsampled bitmap.
     * Runs on the background thread in ~1 ms for 180x380 px.
     */
    private static Bitmap blurBitmapInPlaceCopy(Bitmap src, int radius) {
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 2 || h <= 2) return null;

        int[] pix = new int[w * h];
        src.getPixels(pix, 0, w, 0, 0, w, h);

        if (radius > 0) {
            int[] tmp = new int[w * h];
            boxBlurH(pix, tmp, w, h, radius);
            boxBlurV(tmp, pix, w, h, radius);
            boxBlurH(pix, tmp, w, h, radius);
            boxBlurV(tmp, pix, w, h, radius);
        }

        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(pix, 0, w, 0, 0, w, h);
        return out;
    }

    private static void boxBlurH(int[] src, int[] dst, int w, int h, int r) {
        int div = r + r + 1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int rSum = 0;
            int gSum = 0;
            int bSum = 0;
            for (int i = -r; i <= r; i++) {
                int c = src[row + clamp(i, 0, w - 1)];
                rSum += (c >> 16) & 0xFF;
                gSum += (c >> 8) & 0xFF;
                bSum += c & 0xFF;
            }
            for (int x = 0; x < w; x++) {
                dst[row + x] = 0xFF000000 | ((rSum / div) << 16) | ((gSum / div) << 8) | (bSum / div);
                int addIdx = row + Math.min(w - 1, x + r + 1);
                int subIdx = row + Math.max(0, x - r);
                int cAdd = src[addIdx];
                int cSub = src[subIdx];
                rSum += ((cAdd >> 16) & 0xFF) - ((cSub >> 16) & 0xFF);
                gSum += ((cAdd >> 8) & 0xFF) - ((cSub >> 8) & 0xFF);
                bSum += (cAdd & 0xFF) - (cSub & 0xFF);
            }
        }
    }

    private static void boxBlurV(int[] src, int[] dst, int w, int h, int r) {
        int div = r + r + 1;
        for (int x = 0; x < w; x++) {
            int rSum = 0;
            int gSum = 0;
            int bSum = 0;
            for (int i = -r; i <= r; i++) {
                int c = src[clamp(i, 0, h - 1) * w + x];
                rSum += (c >> 16) & 0xFF;
                gSum += (c >> 8) & 0xFF;
                bSum += c & 0xFF;
            }
            for (int y = 0; y < h; y++) {
                dst[y * w + x] = 0xFF000000 | ((rSum / div) << 16) | ((gSum / div) << 8) | (bSum / div);
                int addIdx = Math.min(h - 1, y + r + 1) * w + x;
                int subIdx = Math.max(0, y - r) * w + x;
                int cAdd = src[addIdx];
                int cSub = src[subIdx];
                rSum += ((cAdd >> 16) & 0xFF) - ((cSub >> 16) & 0xFF);
                gSum += ((cAdd >> 8) & 0xFF) - ((cSub >> 8) & 0xFF);
                bSum += (cAdd & 0xFF) - (cSub & 0xFF);
            }
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
