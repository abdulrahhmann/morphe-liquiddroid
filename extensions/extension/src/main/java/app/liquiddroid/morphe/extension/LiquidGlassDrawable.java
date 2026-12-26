package app.liquiddroid.morphe.extension;

import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.lang.ref.WeakReference;

/**
 * Crash-free Optical LiquidDroid Glass Drawable.
 *
 * - Android 13+ (API 33+) hardware canvas: Executes LiquidLensShader (direct AGSL Paint shader
 *   port of LiquidDroid's lens.wgsl) over the async PixelCopy BitmapShader (or translucent AGSL
 *   lens when backdrop isn't ready yet). Zero RenderNode/RenderEffect cycles.
 * - Android 8-12 (API 26-32) or software canvas: Renders refracted PixelCopy backdrop (with
 *   subtle 1.025x optical magnification matching RuneBackdrop.kt) + calibrated LiquidDroid tint
 *   + directional specular sheen stroke + spring contact lighting.
 * - Responds natively to Android View pressed state & hotspots via isStateful()/onStateChange/setHotspot
 *   without touching host app OnTouchListeners!
 */
final class LiquidGlassDrawable extends Drawable {

    enum Role {
        CHROME_BAR,
        PANEL_CARD,
        CONTROL_PILL,
        DIALOG_SHEET,
        TINTED_CTA
    }

    static final class Config {
        final LiquidDroidPrefs.Recipe recipe;
        final AdaptiveQualityController.Tier quality;
        final boolean dark;
        final boolean refraction;
        final boolean adaptiveColor;
        final float diffusion;
        final boolean contactLight;
        final boolean haptics;
        final boolean reducedTransparency;
        final boolean reducedMotion;

        Config(
                LiquidDroidPrefs.Recipe recipe,
                AdaptiveQualityController.Tier quality,
                boolean dark,
                boolean refraction,
                boolean adaptiveColor,
                float diffusion,
                boolean contactLight,
                boolean haptics,
                boolean reducedTransparency,
                boolean reducedMotion
        ) {
            this.recipe = recipe;
            this.quality = quality;
            this.dark = dark;
            this.refraction = refraction;
            this.adaptiveColor = adaptiveColor;
            this.diffusion = diffusion;
            this.contactLight = contactLight;
            this.haptics = haptics;
            this.reducedTransparency = reducedTransparency;
            this.reducedMotion = reducedMotion;
        }
    }

    private final WeakReference<View> targetRef;
    private final Role role;
    private final float density;
    private final float cornerRadiusPx;
    private final int brandTintColor;

    private WeakReference<LiquidBackdropHost> backdropHostRef;
    private Config config;
    private final LiquidLensShader lensShader;

    // Contact lighting analytical springs (10 Hz rise, 2 Hz release dissipation).
    private final LiquidSpring contactIntensity = new LiquidSpring(0f);
    private final LiquidSpring contactDissipation = new LiquidSpring(0f);
    private float contactLocalDpX = 0f;
    private float contactLocalDpY = 0f;
    private long lastSpringMs = 0L;
    private boolean pressed = false;

    // Reusable drawing state (zero allocations per frame).
    private final RectF boundsF = new RectF();
    private final Path clipPath = new Path();
    private final Paint agslPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint backdropPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint contactPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] viewWinPos = new int[2];

    private int cachedW = -1;
    private int cachedH = -1;
    private int drawableAlpha = 255;

    LiquidGlassDrawable(
            View target,
            LiquidBackdropHost backdropHost,
            Role role,
            float cornerRadiusPx,
            int brandTintColor,
            Config config
    ) {
        this.targetRef = new WeakReference<>(target);
        this.backdropHostRef = new WeakReference<>(backdropHost);
        this.role = role;
        this.density = Math.max(1f, target.getResources().getDisplayMetrics().density);
        this.cornerRadiusPx = Math.max(0f, cornerRadiusPx);
        this.brandTintColor = brandTintColor;
        this.config = config;
        this.lensShader = LiquidLensShader.isSupported() ? new LiquidLensShader() : null;

        sheenPaint.setStyle(Paint.Style.STROKE);
        sheenPaint.setStrokeWidth(Math.max(1f, 1.0f * density));
        fillPaint.setStyle(Paint.Style.FILL);
        contactPaint.setStyle(Paint.Style.FILL);
    }

    void updateConfig(Config nextConfig, LiquidBackdropHost host) {
        this.config = nextConfig;
        if (host != null) {
            this.backdropHostRef = new WeakReference<>(host);
        }
        cachedW = -1;
        invalidateSelf();
    }

    @Override
    public boolean isStateful() {
        return true;
    }

    @Override
    public void setHotspot(float x, float y) {
        Rect b = getBounds();
        if (!b.isEmpty()) {
            contactLocalDpX = (x - b.width() * 0.5f) / density;
            contactLocalDpY = (y - b.height() * 0.5f) / density;
        }
    }

    @Override
    protected boolean onStateChange(int[] state) {
        boolean nowPressed = false;
        if (state != null) {
            for (int s : state) {
                if (s == android.R.attr.state_pressed) {
                    nowPressed = true;
                    break;
                }
            }
        }
        if (nowPressed != pressed) {
            triggerPressState(nowPressed, targetRef.get());
            return true;
        }
        return false;
    }

    void onTouch(View view, MotionEvent event) {
        if (config == null || !config.contactLight || view == null || event == null) {
            return;
        }
        int action = event.getActionMasked();
        float halfW = view.getWidth() * 0.5f;
        float halfH = view.getHeight() * 0.5f;
        if (action == MotionEvent.ACTION_DOWN) {
            contactLocalDpX = (event.getX() - halfW) / density;
            contactLocalDpY = (event.getY() - halfH) / density;
            triggerPressState(true, view);
        } else if (action == MotionEvent.ACTION_MOVE && pressed) {
            contactLocalDpX = (event.getX() - halfW) / density;
            contactLocalDpY = (event.getY() - halfH) / density;
            invalidateSelf();
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            triggerPressState(false, view);
        }
    }

    private void triggerPressState(boolean isPressed, View view) {
        if (config == null || !config.contactLight) {
            pressed = false;
            return;
        }
        pressed = isPressed;
        lastSpringMs = SystemClock.uptimeMillis();
        if (isPressed) {
            if (config.reducedMotion) {
                contactIntensity.snap(1f);
                contactDissipation.snap(0f);
            } else {
                contactDissipation.snap(0f);
                contactIntensity.retarget(1f);
                contactIntensity.stepCriticallyDamped(0.00833, 10.0);
            }
            if (config.haptics && view != null) {
                try {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                } catch (Throwable ignored) {
                }
            }
        } else {
            if (config.reducedMotion) {
                contactIntensity.snap(0f);
                contactDissipation.snap(1f);
            } else {
                contactIntensity.retarget(0f);
                contactDissipation.retarget(1f);
            }
        }
        invalidateSelf();
    }

    @Override
    public void draw(Canvas canvas) {
        try {
            drawInternal(canvas);
        } catch (Throwable ignored) {
            // Never crash host app during draw.
        }
    }

    private void drawInternal(Canvas canvas) {
        Rect bounds = getBounds();
        int w = bounds.width();
        int h = bounds.height();
        if (w <= 1 || h <= 1 || config == null || drawableAlpha <= 0) {
            return;
        }

        stepContactSprings();
        ensureGeometry(w, h);

        int save = canvas.save();
        if (bounds.left != 0 || bounds.top != 0) {
            canvas.translate(bounds.left, bounds.top);
        }

        float opacity = drawableAlpha / 255f;
        boolean reduced = config.reducedTransparency || config.recipe == LiquidDroidPrefs.Recipe.REDUCED;
        if (reduced) {
            drawReducedTransparency(canvas, opacity);
            canvas.restoreToCount(save);
            return;
        }

        LiquidBackdropHost host = backdropHostRef != null ? backdropHostRef.get() : null;
        BitmapShader shader = (host != null) ? host.getShader() : null;
        boolean useOptical = shouldUseOpticalPass();

        boolean drawnAgsl = false;
        if (Build.VERSION.SDK_INT >= 33 && canvas.isHardwareAccelerated() && lensShader != null) {
            float originX = 0f;
            float originY = 0f;
            View target = targetRef.get();
            if (target != null && target.isAttachedToWindow()) {
                target.getLocationInWindow(viewWinPos);
                originX = viewWinPos[0];
                originY = viewWinPos[1];
            }
            float cornerDp = effectiveCornerRadiusPx(w, h) / density;
            float recipeTag = resolveOpticalTag(w, h);
            float veil = resolveVeil();
            int tintArgb = resolveTintArgb();
            boolean wideScatter = (config.quality == AdaptiveQualityController.Tier.FULL)
                    && (config.recipe == LiquidDroidPrefs.Recipe.CLEAR);
            float winW = host != null ? host.getWindowWidth() : 0f;
            float winH = host != null ? host.getWindowHeight() : 0f;

            if (lensShader.bindToPaint(
                    agslPaint,
                    useOptical ? shader : null,
                    w, h,
                    originX, originY,
                    winW, winH,
                    cornerDp,
                    density,
                    opacity,
                    veil,
                    config.dark,
                    recipeTag,
                    wideScatter,
                    config.refraction && useOptical,
                    tintArgb,
                    contactLocalDpX,
                    contactLocalDpY,
                    contactIntensity.position(),
                    contactDissipation.position())) {
                canvas.drawRect(0f, 0f, w, h, agslPaint);
                drawSubtleRimPolish(canvas, opacity);
                drawnAgsl = true;
            }
        }

        if (!drawnAgsl) {
            drawCanvasOpticalFallback(canvas, shader, w, h, opacity);
        }

        canvas.restoreToCount(save);

        if (contactIntensity.isActive() || contactDissipation.isActive()) {
            invalidateSelf();
        }
    }

    private void drawCanvasOpticalFallback(Canvas canvas, BitmapShader shader, int w, int h, float opacity) {
        float veil = resolveVeil();

        if (shader != null) {
            View target = targetRef.get();
            float originX = 0f;
            float originY = 0f;
            if (target != null && target.isAttachedToWindow()) {
                target.getLocationInWindow(viewWinPos);
                originX = viewWinPos[0];
                originY = viewWinPos[1];
            }
            int clipSave = canvas.save();
            canvas.clipPath(clipPath);
            if (config.refraction && shouldUseOpticalPass()) {
                // Subtle 1.025x optical magnification matching LiquidDroid RuneBackdrop.kt.
                canvas.scale(1.025f, 1.025f, w * 0.5f, h * 0.5f);
            }
            canvas.translate(-originX, -originY);
            backdropPaint.setShader(shader);
            backdropPaint.setAlpha(Math.round(255f * opacity));
            canvas.drawRect(originX, originY, originX + w, originY + h, backdropPaint);
            backdropPaint.setShader(null);
            canvas.restoreToCount(clipSave);
        }

        float bodyAlpha = (shader != null ? veil : Math.max(veil, config.dark ? 0.68f : 0.76f)) * opacity;
        int baseColor = (brandTintColor != 0 && config.adaptiveColor && role == Role.TINTED_CTA)
                ? brandTintColor
                : resolveSolidBodyColor();

        fillPaint.setShader(null);
        fillPaint.setColor(withAlpha(baseColor, Math.round(bodyAlpha * 255f)));
        canvas.drawPath(clipPath, fillPaint);

        // Top meniscus sheen & bottom bounce gradient.
        int topGlow = Color.argb(Math.round((config.dark ? 26 : 68) * opacity), 255, 255, 255);
        int midClear = Color.argb(0, 255, 255, 255);
        int botGlow = Color.argb(Math.round((config.dark ? 12 : 24) * opacity), 255, 255, 255);
        fillPaint.setShader(new LinearGradient(
                0f, 0f, 0f, h,
                new int[]{topGlow, midClear, botGlow},
                new float[]{0f, 0.42f, 1f},
                Shader.TileMode.CLAMP));
        canvas.drawPath(clipPath, fillPaint);
        fillPaint.setShader(null);

        drawContactGlowCanvas(canvas, w, h, opacity);
        drawDirectionalSheenStroke(canvas, opacity);
    }

    private void drawReducedTransparency(Canvas canvas, float opacity) {
        int body = (brandTintColor != 0 && role == Role.TINTED_CTA)
                ? brandTintColor
                : resolveSolidBodyColor();
        fillPaint.setShader(null);
        fillPaint.setColor(withAlpha(body, Math.round(255f * opacity)));
        canvas.drawPath(clipPath, fillPaint);

        int ink = config.dark ? 0xFFFAFBFF : 0xFF0A0A0C;
        sheenPaint.setShader(null);
        sheenPaint.setStrokeWidth(Math.max(1f, 0.7f * density));
        sheenPaint.setColor(withAlpha(ink, Math.round(0.13f * 255f * opacity)));
        canvas.drawPath(clipPath, sheenPaint);
    }

    private void drawDirectionalSheenStroke(Canvas canvas, float opacity) {
        float w = boundsF.width();
        float h = boundsF.height();
        float scale = config.dark ? 0.65f : 1.0f;
        int c0 = Color.argb(Math.round(0.38f * 255f * scale * opacity), 255, 255, 255);
        int c1 = Color.argb(Math.round(0.08f * 255f * scale * opacity), 255, 255, 255);
        int c2 = Color.argb(Math.round(0.055f * 255f * opacity), 0, 0, 0);
        int c3 = Color.argb(Math.round(0.22f * 255f * scale * opacity), 255, 255, 255);
        sheenPaint.setStrokeWidth(Math.max(1f, 1.0f * density));
        sheenPaint.setShader(new LinearGradient(
                0f, 0f, w, h,
                new int[]{c0, c1, c2, c3},
                new float[]{0f, 0.36f, 0.70f, 1f},
                Shader.TileMode.CLAMP));
        canvas.drawPath(clipPath, sheenPaint);
        sheenPaint.setShader(null);
    }

    private void drawSubtleRimPolish(Canvas canvas, float opacity) {
        float edgeAlpha = (config.dark ? 0.14f : 0.30f) * opacity;
        sheenPaint.setStrokeWidth(Math.max(0.75f, 0.75f * density));
        sheenPaint.setShader(null);
        sheenPaint.setColor(Color.argb(Math.round(edgeAlpha * 255f), 255, 255, 255));
        canvas.drawPath(clipPath, sheenPaint);
    }

    private void drawContactGlowCanvas(Canvas canvas, int w, int h, float opacity) {
        float spot = contactIntensity.position();
        if (spot <= 0.01f) return;
        float cx = w * 0.5f + contactLocalDpX * density;
        float cy = h * 0.5f + contactLocalDpY * density;
        float halfShort = Math.min(w, h) * 0.5f;
        float radius = Math.max(24f * density, Math.min(1.5f * halfShort, 80f * density)
                * (1f + 2.2f * contactDissipation.position()));

        int save = canvas.save();
        canvas.clipPath(clipPath);
        contactPaint.setColor(Color.argb(Math.round(spot * 64f * opacity), 255, 255, 255));
        canvas.drawCircle(cx, cy, radius, contactPaint);
        canvas.restoreToCount(save);
    }

    private void stepContactSprings() {
        if (!contactIntensity.isActive() && !contactDissipation.isActive()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        double dt = Math.max(0.001, Math.min(0.1, (now - lastSpringMs) / 1000.0));
        lastSpringMs = now;
        if (pressed) {
            contactIntensity.stepCriticallyDamped(dt, 10.0);
        } else {
            contactIntensity.stepCriticallyDamped(dt, 2.0);
            contactDissipation.stepCriticallyDamped(dt, 2.0);
        }
    }

    private boolean shouldUseOpticalPass() {
        if (config.recipe == LiquidDroidPrefs.Recipe.FROSTED) return false;
        if (config.quality == AdaptiveQualityController.Tier.FROSTED) return false;
        if (config.recipe == LiquidDroidPrefs.Recipe.PANEL
                && config.quality == AdaptiveQualityController.Tier.BALANCED) return false;
        return true;
    }

    private float resolveVeil() {
        if (config.recipe == LiquidDroidPrefs.Recipe.CLEAR) return 0.025f;
        if (config.recipe == LiquidDroidPrefs.Recipe.PANEL || role == Role.DIALOG_SHEET) {
            return config.dark ? 0.79f : 0.72f;
        }
        boolean thin = (role == Role.CONTROL_PILL || role == Role.TINTED_CTA);
        if (config.dark) return thin ? 0.28f : 0.34f;
        return thin ? 0.22f : 0.20f;
    }

    private float resolveOpticalTag(int wPx, int hPx) {
        float minDp = Math.min(wPx, hPx) / density;
        if (config.recipe == LiquidDroidPrefs.Recipe.CLEAR) {
            return (minDp > 96f || role == Role.DIALOG_SHEET)
                    ? LiquidLensShader.TAG_CLEAR_LARGE
                    : LiquidLensShader.TAG_CLEAR;
        }
        if (role == Role.CONTROL_PILL || role == Role.TINTED_CTA) {
            return LiquidLensShader.TAG_CONTROL_THIN;
        }
        if (role == Role.DIALOG_SHEET || minDp > 120f) {
            return LiquidLensShader.TAG_REGULAR_LARGE;
        }
        if (role == Role.CHROME_BAR) {
            return LiquidLensShader.TAG_REGULAR_MEDIUM;
        }
        return (minDp < 56f) ? LiquidLensShader.TAG_REGULAR_SMALL : LiquidLensShader.TAG_REGULAR;
    }

    private int resolveTintArgb() {
        if (brandTintColor == 0 || !config.adaptiveColor) return 0;
        if (role == Role.TINTED_CTA) return withAlpha(brandTintColor, 218);
        return 0;
    }

    private int resolveSolidBodyColor() {
        return config.dark ? 0xFF1C1C1E : 0xFFFFFFFF;
    }

    private float effectiveCornerRadiusPx(int w, int h) {
        float maxR = Math.min(w, h) * 0.5f;
        if (cornerRadiusPx > 0.5f) return Math.min(cornerRadiusPx, maxR);
        if (role == Role.CONTROL_PILL || role == Role.TINTED_CTA) return maxR;
        if (role == Role.DIALOG_SHEET) return Math.min(28f * density, maxR);
        if (role == Role.CHROME_BAR) return Math.min(24f * density, maxR);
        return Math.min(20f * density, maxR);
    }

    private void ensureGeometry(int w, int h) {
        if (cachedW == w && cachedH == h) return;
        cachedW = w;
        cachedH = h;
        boundsF.set(0f, 0f, w, h);
        float r = effectiveCornerRadiusPx(w, h);
        clipPath.reset();
        clipPath.addRoundRect(boundsF, r, r, Path.Direction.CW);
    }

    @Override
    public void getOutline(Outline outline) {
        Rect bounds = getBounds();
        if (bounds.isEmpty()) return;
        float r = effectiveCornerRadiusPx(bounds.width(), bounds.height());
        outline.setRoundRect(bounds, r);
    }

    @Override
    public void setAlpha(int alpha) {
        drawableAlpha = Math.max(0, Math.min(255, alpha));
        invalidateSelf();
    }

    @Override
    public int getAlpha() {
        return drawableAlpha;
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        fillPaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    private static int withAlpha(int color, int alpha) {
        int clamped = Math.max(0, Math.min(255, alpha));
        return (color & 0x00FFFFFF) | (clamped << 24);
    }
}
