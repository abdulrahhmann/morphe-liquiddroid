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
 * Optical LiquidDroid Glass Drawable with built-in floating card/bar insets, soft elevation
 * shadows, directional Fresnel catchlights (no flat white borders), and native hotspot contact light.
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

    private final LiquidSpring contactIntensity = new LiquidSpring(0f);
    private final LiquidSpring contactDissipation = new LiquidSpring(0f);
    private float contactLocalDpX = 0f;
    private float contactLocalDpY = 0f;
    private long lastSpringMs = 0L;
    private boolean pressed = false;

    private final RectF glassRect = new RectF();
    private final RectF shadowRect = new RectF();
    private final Path clipPath = new Path();
    private final Paint agslPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint backdropPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint contactPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] viewScreenPos = new int[2];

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
        sheenPaint.setStrokeWidth(Math.max(1f, 0.9f * density));
        fillPaint.setStyle(Paint.Style.FILL);
        shadowPaint.setStyle(Paint.Style.FILL);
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
        if (!glassRect.isEmpty()) {
            contactLocalDpX = (x - glassRect.centerX()) / density;
            contactLocalDpY = (y - glassRect.centerY()) / density;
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
        float cx = glassRect.isEmpty() ? view.getWidth() * 0.5f : glassRect.centerX();
        float cy = glassRect.isEmpty() ? view.getHeight() * 0.5f : glassRect.centerY();
        if (action == MotionEvent.ACTION_DOWN) {
            contactLocalDpX = (event.getX() - cx) / density;
            contactLocalDpY = (event.getY() - cy) / density;
            triggerPressState(true, view);
        } else if (action == MotionEvent.ACTION_MOVE && pressed) {
            contactLocalDpX = (event.getX() - cx) / density;
            contactLocalDpY = (event.getY() - cy) / density;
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
        }
    }

    private void drawInternal(Canvas canvas) {
        Rect bounds = getBounds();
        int w = bounds.width();
        int h = bounds.height();
        if (w <= 2 || h <= 2 || config == null || drawableAlpha <= 0) {
            return;
        }

        stepContactSprings();
        ensureGeometry(w, h);
        float gw = glassRect.width();
        float gh = glassRect.height();
        if (gw <= 2f || gh <= 2f) {
            return;
        }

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

        // Subtle ambient elevation shadow tucked neatly under floating cards & bars.
        drawSoftShadow(canvas, opacity);

        LiquidBackdropHost host = backdropHostRef != null ? backdropHostRef.get() : null;
        BitmapShader shader = (host != null) ? host.getShader() : null;
        boolean useOptical = shouldUseOpticalPass();

        boolean drawnAgsl = false;
        if (Build.VERSION.SDK_INT >= 33 && canvas.isHardwareAccelerated() && lensShader != null) {
            float originX = glassRect.left;
            float originY = glassRect.top;
            View target = targetRef.get();
            if (target != null && target.isAttachedToWindow()) {
                target.getLocationOnScreen(viewScreenPos);
                originX = viewScreenPos[0] + glassRect.left;
                originY = viewScreenPos[1] + glassRect.top;
            }
            float cornerDp = effectiveCornerRadiusPx(gw, gh) / density;
            float recipeTag = resolveOpticalTag(gw, gh);
            float veil = resolveVeil();
            int tintArgb = resolveTintArgb();
            boolean wideScatter = (config.quality == AdaptiveQualityController.Tier.FULL)
                    && (config.recipe == LiquidDroidPrefs.Recipe.CLEAR);
            float winW = host != null ? host.getWindowWidth() : 0f;
            float winH = host != null ? host.getWindowHeight() : 0f;
            float glassOpacity = resolveGlassOpacity() * opacity;

            if (lensShader.bindToPaint(
                    agslPaint,
                    useOptical ? shader : null,
                    gw, gh,
                    originX, originY,
                    winW, winH,
                    cornerDp,
                    density,
                    glassOpacity,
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
                int innerSave = canvas.save();
                canvas.translate(glassRect.left, glassRect.top);
                canvas.drawRect(0f, 0f, gw, gh, agslPaint);
                canvas.restoreToCount(innerSave);
                drawnAgsl = true;
            }
        }

        if (!drawnAgsl) {
            drawCanvasOpticalFallback(canvas, shader, gw, gh, opacity);
        }

        canvas.restoreToCount(save);

        if (contactIntensity.isActive() || contactDissipation.isActive()) {
            invalidateSelf();
        }
    }

    private void drawSoftShadow(Canvas canvas, float opacity) {
        if (role != Role.PANEL_CARD && role != Role.CHROME_BAR) {
            return;
        }
        float r = effectiveCornerRadiusPx(glassRect.width(), glassRect.height());
        shadowRect.set(glassRect.left, glassRect.top + 1.5f * density, glassRect.right, glassRect.bottom + 2.5f * density);
        int shadowAlpha = Math.round((config.dark ? 68f : 26f) * opacity);
        shadowPaint.setColor(Color.argb(shadowAlpha, 0, 0, 0));
        canvas.drawRoundRect(shadowRect, r, r, shadowPaint);
    }

    private void drawCanvasOpticalFallback(Canvas canvas, BitmapShader shader, float gw, float gh, float opacity) {
        float veil = resolveVeil();
        float glassOpacity = resolveGlassOpacity() * opacity;

        if (shader != null) {
            View target = targetRef.get();
            float originX = glassRect.left;
            float originY = glassRect.top;
            if (target != null && target.isAttachedToWindow()) {
                target.getLocationOnScreen(viewScreenPos);
                originX = viewScreenPos[0] + glassRect.left;
                originY = viewScreenPos[1] + glassRect.top;
            }
            int clipSave = canvas.save();
            canvas.clipPath(clipPath);
            if (config.refraction && shouldUseOpticalPass()) {
                canvas.scale(1.025f, 1.025f, glassRect.centerX(), glassRect.centerY());
            }
            canvas.translate(glassRect.left - originX, glassRect.top - originY);
            backdropPaint.setShader(shader);
            backdropPaint.setAlpha(Math.round(255f * glassOpacity));
            canvas.drawRect(originX, originY, originX + gw, originY + gh, backdropPaint);
            backdropPaint.setShader(null);
            canvas.restoreToCount(clipSave);
        }

        float bodyAlpha = (shader != null ? veil : Math.max(veil, config.dark ? 0.62f : 0.76f)) * glassOpacity;
        int baseColor = (brandTintColor != 0 && config.adaptiveColor && role == Role.TINTED_CTA)
                ? brandTintColor
                : resolveSolidBodyColor();

        fillPaint.setShader(null);
        fillPaint.setColor(withAlpha(baseColor, Math.round(bodyAlpha * 255f)));
        canvas.drawPath(clipPath, fillPaint);

        int topGlow = Color.argb(Math.round((config.dark ? 20 : 54) * opacity), 255, 255, 255);
        int midClear = Color.argb(0, 255, 255, 255);
        int botGlow = Color.argb(Math.round((config.dark ? 10 : 20) * opacity), 255, 255, 255);
        fillPaint.setShader(new LinearGradient(
                glassRect.left, glassRect.top, glassRect.left, glassRect.bottom,
                new int[]{topGlow, midClear, botGlow},
                new float[]{0f, 0.38f, 1f},
                Shader.TileMode.CLAMP));
        canvas.drawPath(clipPath, fillPaint);
        fillPaint.setShader(null);

        drawContactGlowCanvas(canvas, opacity);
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
        float scale = config.dark ? 0.55f : 0.90f;
        int c0 = Color.argb(Math.round(0.36f * 255f * scale * opacity), 255, 255, 255);
        int c1 = Color.argb(Math.round(0.05f * 255f * scale * opacity), 255, 255, 255);
        int c2 = Color.argb(Math.round(0.04f * 255f * opacity), 0, 0, 0);
        int c3 = Color.argb(Math.round(0.20f * 255f * scale * opacity), 255, 255, 255);
        sheenPaint.setStrokeWidth(Math.max(0.8f, 0.9f * density));
        sheenPaint.setShader(new LinearGradient(
                glassRect.left, glassRect.top, glassRect.right, glassRect.bottom,
                new int[]{c0, c1, c2, c3},
                new float[]{0f, 0.35f, 0.70f, 1f},
                Shader.TileMode.CLAMP));
        canvas.drawPath(clipPath, sheenPaint);
        sheenPaint.setShader(null);
    }

    private void drawContactGlowCanvas(Canvas canvas, float opacity) {
        float spot = contactIntensity.position();
        if (spot <= 0.01f) return;
        float cx = glassRect.centerX() + contactLocalDpX * density;
        float cy = glassRect.centerY() + contactLocalDpY * density;
        float halfShort = Math.min(glassRect.width(), glassRect.height()) * 0.5f;
        float radius = Math.max(24f * density, Math.min(1.5f * halfShort, 80f * density)
                * (1f + 2.2f * contactDissipation.position()));

        int save = canvas.save();
        canvas.clipPath(clipPath);
        contactPaint.setColor(Color.argb(Math.round(spot * 56f * opacity), 255, 255, 255));
        canvas.drawCircle(cx, cy, radius, contactPaint);
        canvas.restoreToCount(save);
    }

    private void stepContactSprings() {
        if (!contactIntensity.isActive() && !contactDissipation.isActive()) return;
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

    private float resolveGlassOpacity() {
        if (config.recipe == LiquidDroidPrefs.Recipe.CLEAR) return 0.78f;
        if (config.recipe == LiquidDroidPrefs.Recipe.PANEL || role == Role.DIALOG_SHEET) return 0.93f;
        if (role == Role.CHROME_BAR) return 0.88f;
        return 0.84f;
    }

    private float resolveVeil() {
        if (config.recipe == LiquidDroidPrefs.Recipe.CLEAR) return 0.08f;
        if (config.recipe == LiquidDroidPrefs.Recipe.PANEL || role == Role.DIALOG_SHEET) {
            return config.dark ? 0.68f : 0.66f;
        }
        boolean thin = (role == Role.CONTROL_PILL || role == Role.TINTED_CTA);
        if (config.dark) return thin ? 0.32f : 0.44f;
        return thin ? 0.24f : 0.34f;
    }

    private float resolveOpticalTag(float wPx, float hPx) {
        float minDp = Math.min(wPx, hPx) / density;
        if (config.recipe == LiquidDroidPrefs.Recipe.CLEAR) {
            return (minDp > 96f || role == Role.DIALOG_SHEET)
                    ? LiquidLensShader.TAG_CLEAR_LARGE
                    : LiquidLensShader.TAG_CLEAR;
        }
        if (role == Role.CONTROL_PILL || role == Role.TINTED_CTA) return LiquidLensShader.TAG_CONTROL_THIN;
        if (role == Role.DIALOG_SHEET || minDp > 120f) return LiquidLensShader.TAG_REGULAR_LARGE;
        if (role == Role.CHROME_BAR) return LiquidLensShader.TAG_REGULAR_MEDIUM;
        return (minDp < 56f) ? LiquidLensShader.TAG_REGULAR_SMALL : LiquidLensShader.TAG_REGULAR;
    }

    private int resolveTintArgb() {
        if (brandTintColor == 0 || !config.adaptiveColor) return 0;
        if (role == Role.TINTED_CTA) return withAlpha(brandTintColor, 205);
        return 0;
    }

    private int resolveSolidBodyColor() {
        return config.dark ? 0xFF14161D : 0xFFFFFFFF;
    }

    private float effectiveCornerRadiusPx(float w, float h) {
        float maxR = Math.min(w, h) * 0.5f;
        if (cornerRadiusPx > 0.5f) return Math.min(cornerRadiusPx, maxR);
        if (role == Role.CONTROL_PILL || role == Role.TINTED_CTA) return maxR;
        if (role == Role.DIALOG_SHEET) return Math.min(26f * density, maxR);
        if (role == Role.CHROME_BAR) return Math.min(22f * density, maxR);
        return Math.min(18f * density, maxR);
    }

    /**
     * Computes clean floating card/bar insets inside the view bounds without mutating layout margins.
     */
    private void ensureGeometry(int w, int h) {
        if (cachedW == w && cachedH == h) return;
        cachedW = w;
        cachedH = h;

        float insetX = 0f;
        float insetY = 0f;
        if (role == Role.PANEL_CARD) {
            // Only apply floating edge insets on wide list rows/cards so narrow side-by-side cards stay balanced.
            if (w > 220f * density) {
                insetX = 8f * density;
            }
            if (h > 44f * density) {
                insetY = 3.5f * density;
            }
        } else if (role == Role.CHROME_BAR) {
            if (w > 220f * density) {
                insetX = 6f * density;
            }
            if (h > 42f * density) {
                insetY = 3f * density;
            }
        } else if (role == Role.CONTROL_PILL || role == Role.TINTED_CTA) {
            insetX = Math.min(1.5f * density, w * 0.04f);
            insetY = Math.min(1.5f * density, h * 0.04f);
        }

        glassRect.set(insetX, insetY, Math.max(insetX + 2f, w - insetX), Math.max(insetY + 2f, h - insetY));
        float r = effectiveCornerRadiusPx(glassRect.width(), glassRect.height());
        clipPath.reset();
        clipPath.addRoundRect(glassRect, r, r, Path.Direction.CW);
    }

    @Override
    public void getOutline(Outline outline) {
        Rect bounds = getBounds();
        if (bounds.isEmpty()) return;
        ensureGeometry(bounds.width(), bounds.height());
        float r = effectiveCornerRadiusPx(glassRect.width(), glassRect.height());
        outline.setRoundRect(
                Math.round(glassRect.left),
                Math.round(glassRect.top),
                Math.round(glassRect.right),
                Math.round(glassRect.bottom),
                r);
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
