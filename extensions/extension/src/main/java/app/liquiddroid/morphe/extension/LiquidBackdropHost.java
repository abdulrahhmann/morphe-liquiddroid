package app.liquiddroid.morphe.extension;

import android.app.Activity;
import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.View;
import android.view.Window;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Dual-mode Liquid Glass backdrop engine:
 * - LIVE mode (default): Leaves the host app's native UI & background completely untouched and
 *   asynchronously captures the live Activity Window via GPU PixelCopy into a blurred, screen-aligned
 *   BitmapShader so floating glass controls, dialogs, bottom sheets, popups, and the Mixer genuinely
 *   blur and optically refract the real app content behind them — with zero RenderNode crashes.
 * - WALLPAPER / RIBBON / PEARL / COAST modes (optional): Installs a LiquidDroid gallery or device
 *   wallpaper backdrop on the window and supplies its refraction map to the glass lens shader.
 */
final class LiquidBackdropHost {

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

    private static final int BACKDROP_W = 216;
    private static final int BACKDROP_H = 468;
    private static final int LIVE_DIVISOR = 4;
    private static final int LIVE_MAX_DIM = 360;
    private static final long LIVE_CAPTURE_DEBOUNCE_MS = 320L;

    private static volatile Handler bgHandler;
    private static final Object BG_LOCK = new Object();
    private static Bitmap cachedWallpaperSource;
    private static boolean triedSystemWallpaper = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean copyInFlight = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);

    private LiquidDroidPrefs.Backdrop cachedBackdrop;
    private boolean cachedDark;
    private int cachedDiffusionBucket = -1;
    private volatile int cachedScreenW = -1;
    private volatile int cachedScreenH = -1;

    private Bitmap windowBitmap;
    private Bitmap refractionBitmap;
    private Bitmap liveScratchBitmap;
    private volatile BitmapShader refractionShader;
    private long lastLiveCaptureMs = 0L;

    private static Handler getBgHandler() {
        Handler h = bgHandler;
        if (h != null) return h;
        synchronized (BG_LOCK) {
            if (bgHandler == null) {
                HandlerThread t = new HandlerThread("LiquidDroidLiveCapture");
                t.setDaemon(true);
                t.start();
                bgHandler = new Handler(t.getLooper());
            }
            return bgHandler;
        }
    }

    void ensureReady(
            Activity activity,
            LiquidDroidPrefs.Backdrop backdrop,
            boolean dark,
            float diffusion,
            int screenW,
            int screenH,
            Runnable onUpdated
    ) {
        if (activity == null || screenW <= 0 || screenH <= 0) {
            return;
        }
        if (backdrop == LiquidDroidPrefs.Backdrop.LIVE) {
            boolean modeSwitched = (cachedBackdrop != LiquidDroidPrefs.Backdrop.LIVE);
            cachedBackdrop = LiquidDroidPrefs.Backdrop.LIVE;
            windowBitmap = null;
            requestLiveWindowCapture(activity, diffusion, modeSwitched, onUpdated);
            return;
        }

        int diffBucket = Math.round(diffusion * 10f);
        boolean styleChanged = (backdrop != cachedBackdrop)
                || (dark != cachedDark)
                || (diffBucket != cachedDiffusionBucket)
                || windowBitmap == null || windowBitmap.isRecycled()
                || refractionBitmap == null || refractionBitmap.isRecycled();

        if (styleChanged) {
            Bitmap base = generateStaticBase(activity, backdrop, dark);
            if (base == null || base.isRecycled()) return;

            int refractBlur = clamp(Math.round(1f + diffusion * 5f), 1, 7);
            int bgBlur = clamp(Math.round(3f + diffusion * 9f), 2, 14);
            refractionBitmap = blurAndGrade(base, refractBlur, dark, false);
            windowBitmap = blurAndGrade(base, bgBlur, dark, true);

            cachedBackdrop = backdrop;
            cachedDark = dark;
            cachedDiffusionBucket = diffBucket;
            refractionShader = null;
            cachedScreenW = -1;
            cachedScreenH = -1;
        }

        if (refractionShader == null || cachedScreenW != screenW || cachedScreenH != screenH) {
            if (refractionBitmap != null && !refractionBitmap.isRecycled()) {
                BitmapShader shader = new BitmapShader(
                        refractionBitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                Matrix m = new Matrix();
                float bw = refractionBitmap.getWidth();
                float bh = refractionBitmap.getHeight();
                float scale = Math.max(screenW / bw, screenH / bh);
                m.setScale(scale, scale);
                m.postTranslate((screenW - bw * scale) * 0.5f, (screenH - bh * scale) * 0.5f);
                shader.setLocalMatrix(m);
                refractionShader = shader;
                cachedScreenW = screenW;
                cachedScreenH = screenH;
            }
        }
    }

    /**
     * Asynchronously captures the live Activity Window via GPU PixelCopy into a smoothly blurred
     * screen-aligned BitmapShader. Because Dialogs/Sheets/Popups/Mixer live in their own Window,
     * capturing activity.getWindow() captures 100% unobstructed live app content behind them.
     */
    void requestLiveWindowCapture(Activity activity, float diffusion, boolean force, Runnable onUpdated) {
        if (released.get() || activity == null || Build.VERSION.SDK_INT < 26) return;
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Window window = activity.getWindow();
        if (window == null) return;
        View decor = window.peekDecorView();
        if (decor == null || !decor.isAttachedToWindow()) return;

        int winW = decor.getWidth();
        int winH = decor.getHeight();
        if (winW < 48 || winH < 48) return;

        long now = SystemClock.uptimeMillis();
        if (!force && (now - lastLiveCaptureMs) < LIVE_CAPTURE_DEBOUNCE_MS) return;
        if (!copyInFlight.compareAndSet(false, true)) return;

        lastLiveCaptureMs = now;
        final int targetW = clamp(winW / LIVE_DIVISOR, 48, LIVE_MAX_DIM);
        final int targetH = clamp(winH / LIVE_DIVISOR, 48, LIVE_MAX_DIM);
        // Smooth optical blur equivalent to ~14-36 dp on screen so text behind glass melts into frosted bokeh.
        final int blurRad = clamp(Math.round(3f + diffusion * 9f), 2, 13);
        final WeakReference<Runnable> cbRef = new WeakReference<>(onUpdated);

        try {
            if (liveScratchBitmap == null || liveScratchBitmap.isRecycled()
                    || liveScratchBitmap.getWidth() != targetW || liveScratchBitmap.getHeight() != targetH) {
                liveScratchBitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
            }
            final Bitmap copyTarget = liveScratchBitmap;
            PixelCopy.request(window, copyTarget, result -> {
                try {
                    if (released.get() || result != PixelCopy.SUCCESS || copyTarget.isRecycled()) {
                        return;
                    }
                    Bitmap blurred = blurOnly(copyTarget, blurRad);
                    if (blurred == null || blurred.isRecycled()) return;

                    BitmapShader shader = new BitmapShader(blurred, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    Matrix m = new Matrix();
                    m.setScale((float) winW / blurred.getWidth(), (float) winH / blurred.getHeight());
                    shader.setLocalMatrix(m);

                    refractionBitmap = blurred;
                    refractionShader = shader;
                    cachedScreenW = winW;
                    cachedScreenH = winH;

                    Runnable cb = cbRef.get();
                    if (cb != null && !released.get()) {
                        mainHandler.post(cb);
                    }
                } catch (Throwable ignored) {
                } finally {
                    copyInFlight.set(false);
                }
            }, getBgHandler());
        } catch (Throwable ignored) {
            copyInFlight.set(false);
        }
    }

    Drawable createWindowDrawable(Context context) {
        if (cachedBackdrop == LiquidDroidPrefs.Backdrop.LIVE || windowBitmap == null || windowBitmap.isRecycled()) {
            return null;
        }
        return new BitmapDrawable(context.getResources(), windowBitmap);
    }

    BitmapShader getShader() {
        return refractionShader;
    }

    int getWindowWidth() {
        return cachedScreenW;
    }

    int getWindowHeight() {
        return cachedScreenH;
    }

    void release() {
        released.set(true);
        refractionShader = null;
        windowBitmap = null;
        refractionBitmap = null;
        liveScratchBitmap = null;
    }

    private static Bitmap generateStaticBase(Context context, LiquidDroidPrefs.Backdrop backdrop, boolean dark) {
        if (backdrop == LiquidDroidPrefs.Backdrop.WALLPAPER) {
            Bitmap wp = loadSystemWallpaper(context);
            if (wp != null && !wp.isRecycled()) return wp;
            return renderRibbon(dark);
        }
        if (backdrop == LiquidDroidPrefs.Backdrop.PEARL) return renderPearl(dark);
        if (backdrop == LiquidDroidPrefs.Backdrop.COAST) return renderCoast(dark);
        return renderRibbon(dark);
    }

    private static Bitmap renderRibbon(boolean dark) {
        int[] pix = new int[BACKDROP_W * BACKDROP_H];
        float dk = dark ? 1.0f : 0.0f;
        float iceHiR = mix(0.91f, 0.035f, dk), iceHiG = mix(0.95f, 0.065f, dk), iceHiB = mix(0.99f, 0.135f, dk);
        float iceLoR = mix(0.74f, 0.055f, dk), iceLoG = mix(0.86f, 0.135f, dk), iceLoB = mix(0.97f, 0.285f, dk);
        float glassR = mix(0.18f, 0.085f, dk), glassG = mix(0.50f, 0.275f, dk), glassB = mix(0.93f, 0.680f, dk);
        float accentR = mix(0.08f, 0.06f, dk), accentG = mix(0.72f, 0.58f, dk), accentB = mix(0.98f, 0.88f, dk);
        float violetR = mix(0.56f, 0.42f, dk), violetG = mix(0.38f, 0.22f, dk), violetB = mix(0.94f, 0.78f, dk);

        for (int py = 0; py < BACKDROP_H; py++) {
            float y = (py + 0.5f) / BACKDROP_H;
            for (int px = 0; px < BACKDROP_W; px++) {
                float s = (px + 0.5f) / BACKDROP_W - 0.5f;
                float grad = smoothstep(-0.15f, 1.05f, y + 0.26f * s);
                float r = mix(iceHiR, iceLoR, grad), g = mix(iceHiG, iceLoG, grad), b = mix(iceHiB, iceLoB, grad);
                float tilt = s / (1.0f + 0.8f * s * s);
                float g1 = (float) Math.exp(-2.4 * (s - 0.18) * (s - 0.18));
                float g2 = (float) Math.exp(-2.8 * (s + 0.26) * (s + 0.26));
                float g3 = (float) Math.exp(-2.1 * (s - 0.30) * (s - 0.30));
                float d1 = y - (0.34f - 0.18f * g1 - 0.09f * tilt);
                float d2 = y - (0.58f - 0.20f * g2 + 0.12f * tilt);
                float d3 = y - (0.82f - 0.22f * g3 - 0.08f * tilt);
                float f1 = (float) Math.exp(-d1 * d1 * 28.0);
                float f2 = (float) Math.exp(-d2 * d2 * 22.0);
                float f3 = (float) Math.exp(-d3 * d3 * 24.0);
                r = mix(r, glassR, f1 * 0.52f); g = mix(g, glassG, f1 * 0.52f); b = mix(b, glassB, f1 * 0.52f);
                r = mix(r, accentR, f2 * (0.45f + 0.35f * g2)); g = mix(g, accentG, f2 * (0.45f + 0.35f * g2)); b = mix(b, accentB, f2 * (0.45f + 0.35f * g2));
                r = mix(r, violetR, f3 * (0.42f + 0.30f * g3)); g = mix(g, violetG, f3 * (0.42f + 0.30f * g3)); b = mix(b, violetB, f3 * (0.42f + 0.30f * g3));
                pix[py * BACKDROP_W + px] = packRgb(r, g, b);
            }
        }
        Bitmap bmp = Bitmap.createBitmap(BACKDROP_W, BACKDROP_H, Bitmap.Config.ARGB_8888);
        bmp.setPixels(pix, 0, BACKDROP_W, 0, 0, BACKDROP_W, BACKDROP_H);
        return bmp;
    }

    private static Bitmap renderPearl(boolean dark) {
        int[] pix = new int[BACKDROP_W * BACKDROP_H];
        float night = dark ? 1.0f : 0.0f;
        float inkR = mix(0.88f, 0.025f, night), inkG = mix(0.85f, 0.030f, night), inkB = mix(0.82f, 0.070f, night);
        float steelR = mix(0.68f, 0.22f, night), steelG = mix(0.74f, 0.27f, night), steelB = mix(0.86f, 0.46f, night);
        float honeyR = mix(0.92f, 0.34f, night), honeyG = mix(0.76f, 0.24f, night), honeyB = mix(0.56f, 0.44f, night);

        for (int py = 0; py < BACKDROP_H; py++) {
            float y = (py + 0.5f) / BACKDROP_H;
            for (int px = 0; px < BACKDROP_W; px++) {
                float x = (px + 0.5f) / BACKDROP_W;
                float curl = (x - 0.48f) + 0.24f * (float) Math.exp(-Math.pow((y - 0.72) * 3.8, 2));
                float coolT = 0.22f + 0.78f * smoothstep(-0.22f, 0.38f, curl);
                float r = mix(inkR, steelR, coolT), g = mix(inkG, steelG, coolT), b = mix(inkB, steelB, coolT);
                float fan = (x - 0.38f) + 0.42f * smoothstep(0.18f, 0.85f, y);
                float warmBand = (float) Math.exp(-fan * fan * 10.0);
                r = mix(r, honeyR, warmBand * 0.55f); g = mix(g, honeyG, warmBand * 0.55f); b = mix(b, honeyB, warmBand * 0.55f);
                pix[py * BACKDROP_W + px] = packRgb(r, g, b);
            }
        }
        Bitmap bmp = Bitmap.createBitmap(BACKDROP_W, BACKDROP_H, Bitmap.Config.ARGB_8888);
        bmp.setPixels(pix, 0, BACKDROP_W, 0, 0, BACKDROP_W, BACKDROP_H);
        return bmp;
    }

    private static Bitmap renderCoast(boolean dark) {
        int[] pix = new int[BACKDROP_W * BACKDROP_H];
        float dk = dark ? 1.0f : 0.0f;
        float skyR = mix(0.24f, 0.045f, dk), skyG = mix(0.54f, 0.070f, dk), skyB = mix(0.88f, 0.220f, dk);
        float hazeR = mix(0.96f, 0.68f, dk), hazeG = mix(0.76f, 0.28f, dk), hazeB = mix(0.64f, 0.42f, dk);
        float seaR = mix(0.16f, 0.030f, dk), seaG = mix(0.38f, 0.095f, dk), seaB = mix(0.66f, 0.205f, dk);

        for (int py = 0; py < BACKDROP_H; py++) {
            float y = (py + 0.5f) / BACKDROP_H;
            for (int px = 0; px < BACKDROP_W; px++) {
                float sx = (px + 0.5f) / BACKDROP_W - 0.52f;
                float horizon = smoothstep(0.05f, 0.55f, y);
                float r = mix(skyR, hazeR, horizon), g = mix(skyG, hazeG, horizon), b = mix(skyB, hazeB, horizon);
                float water = smoothstep(0.54f, 0.62f, y);
                if (water > 0.001f) {
                    float depth = clamp01((y - 0.54f) / 0.46f);
                    r = mix(r, mix(hazeR * 0.65f, seaR, 0.40f + 0.60f * depth), water);
                    g = mix(g, mix(hazeG * 0.65f, seaG, 0.40f + 0.60f * depth), water);
                    b = mix(b, mix(hazeB * 0.65f, seaB, 0.40f + 0.60f * depth), water);
                }
                pix[py * BACKDROP_W + px] = packRgb(r, g, b);
            }
        }
        Bitmap bmp = Bitmap.createBitmap(BACKDROP_W, BACKDROP_H, Bitmap.Config.ARGB_8888);
        bmp.setPixels(pix, 0, BACKDROP_W, 0, 0, BACKDROP_W, BACKDROP_H);
        return bmp;
    }

    private static Bitmap loadSystemWallpaper(Context context) {
        if (cachedWallpaperSource != null && !cachedWallpaperSource.isRecycled()) return cachedWallpaperSource;
        if (triedSystemWallpaper || context == null || Build.VERSION.SDK_INT < 24) return null;
        triedSystemWallpaper = true;
        Bitmap bmp = tryReadWallpaper(context, WallpaperManager.FLAG_LOCK);
        if (bmp == null) bmp = tryReadWallpaper(context, WallpaperManager.FLAG_SYSTEM);
        cachedWallpaperSource = bmp;
        return bmp;
    }

    private static Bitmap tryReadWallpaper(Context context, int flag) {
        ParcelFileDescriptor pfd = null;
        try {
            WallpaperManager wm = WallpaperManager.getInstance(context.getApplicationContext());
            pfd = wm.getWallpaperFile(flag);
            if (pfd == null) return null;
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFileDescriptor(pfd.getFileDescriptor(), null, bounds);
            int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
            int sample = 1;
            while (maxDim / sample > 480) sample <<= 1;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFileDescriptor(pfd.getFileDescriptor(), null, opts);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (pfd != null) {
                try { pfd.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static Bitmap blurOnly(Bitmap src, int radius) {
        int w = src.getWidth(), h = src.getHeight();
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

    private static Bitmap blurAndGrade(Bitmap src, int radius, boolean dark, boolean dimForWindow) {
        int w = src.getWidth(), h = src.getHeight();
        if (w <= 2 || h <= 2) return src;
        int[] pix = new int[w * h];
        src.getPixels(pix, 0, w, 0, 0, w, h);
        if (radius > 0) {
            int[] tmp = new int[w * h];
            boxBlurH(pix, tmp, w, h, radius);
            boxBlurV(tmp, pix, w, h, radius);
            boxBlurH(pix, tmp, w, h, radius);
            boxBlurV(tmp, pix, w, h, radius);
        }
        float mul = dark ? (dimForWindow ? 0.42f : 0.85f) : (dimForWindow ? 1.0f : 1.04f);
        float lift = dark ? 0f : (dimForWindow ? 28f : 10f);
        for (int i = 0; i < pix.length; i++) {
            int c = pix[i];
            int r = clamp(Math.round(((c >> 16) & 0xFF) * mul + lift), 0, 255);
            int g = clamp(Math.round(((c >> 8) & 0xFF) * mul + lift), 0, 255);
            int b = clamp(Math.round((c & 0xFF) * mul + lift), 0, 255);
            pix[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(pix, 0, w, 0, 0, w, h);
        return out;
    }

    private static void boxBlurH(int[] src, int[] dst, int w, int h, int r) {
        int div = r + r + 1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int rSum = 0, gSum = 0, bSum = 0;
            for (int i = -r; i <= r; i++) {
                int c = src[row + clamp(i, 0, w - 1)];
                rSum += (c >> 16) & 0xFF; gSum += (c >> 8) & 0xFF; bSum += c & 0xFF;
            }
            for (int x = 0; x < w; x++) {
                dst[row + x] = 0xFF000000 | ((rSum / div) << 16) | ((gSum / div) << 8) | (bSum / div);
                int cAdd = src[row + Math.min(w - 1, x + r + 1)];
                int cSub = src[row + Math.max(0, x - r)];
                rSum += ((cAdd >> 16) & 0xFF) - ((cSub >> 16) & 0xFF);
                gSum += ((cAdd >> 8) & 0xFF) - ((cSub >> 8) & 0xFF);
                bSum += (cAdd & 0xFF) - (cSub & 0xFF);
            }
        }
    }

    private static void boxBlurV(int[] src, int[] dst, int w, int h, int r) {
        int div = r + r + 1;
        for (int x = 0; x < w; x++) {
            int rSum = 0, gSum = 0, bSum = 0;
            for (int i = -r; i <= r; i++) {
                int c = src[clamp(i, 0, h - 1) * w + x];
                rSum += (c >> 16) & 0xFF; gSum += (c >> 8) & 0xFF; bSum += c & 0xFF;
            }
            for (int y = 0; y < h; y++) {
                dst[y * w + x] = 0xFF000000 | ((rSum / div) << 16) | ((gSum / div) << 8) | (bSum / div);
                int cAdd = src[Math.min(h - 1, y + r + 1) * w + x];
                int cSub = src[Math.max(0, y - r) * w + x];
                rSum += ((cAdd >> 16) & 0xFF) - ((cSub >> 16) & 0xFF);
                gSum += ((cAdd >> 8) & 0xFF) - ((cSub >> 8) & 0xFF);
                bSum += (cAdd & 0xFF) - (cSub & 0xFF);
            }
        }
    }

    private static int packRgb(float r, float g, float b) {
        return Color.rgb(
                clamp(Math.round(clamp01(r) * 255f), 0, 255),
                clamp(Math.round(clamp01(g) * 255f), 0, 255),
                clamp(Math.round(clamp01(b) * 255f), 0, 255));
    }

    private static float mix(float a, float b, float t) { return a + (b - a) * t; }
    private static float clamp01(float v) { return Math.max(0f, Math.min(1f, v)); }
    private static float smoothstep(float e0, float e1, float x) {
        float t = clamp01((x - e0) / (e1 - e0));
        return t * t * (3f - 2f * t);
    }
    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
}
