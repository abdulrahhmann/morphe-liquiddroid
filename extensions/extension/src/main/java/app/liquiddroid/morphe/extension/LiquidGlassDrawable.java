package app.liquiddroid.morphe.extension;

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
import android.graphics.RecordingCanvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.lang.ref.WeakReference;

/**
 * Optical LiquidDroid Glass Drawable applied to views across any host Android app.
 *
 * Rendering paths by Android API level & quality mode:
 * - Android 13+ (API 33+): Live RenderNode backdrop -> GlassSample downsampling ->
 *   pre-blur -> LiquidLensShader (AGSL port of lens.wgsl) with real-time refraction,
 *   display-space luminance/chroma grading, edge_gloss, and spring contact light.
 * - Android 12 (API 31-32): Live RenderNode backdrop -> GlassSample downsampling ->
 *   RenderEffect blur + 1.025x optical magnification (matching RuneBackdrop.kt) +
 *   calibrated tint + LiquidDroid directional sheen rim.
 * - Android 8-11 (API 26-30) or software canvas / Reduced Transparency: Multi-pass
 *   optical Canvas glass with continuous corner silhouette, directional specular rim,
 *   and spring-driven contact glow.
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
        final float diffusion; // 0..1 (0.5 = LiquidDroid calibration baseline)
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
    private final int brandTintColor; // 0 if untinted

    private WeakReference<LiquidBackdropHost> backdropHostRef;
    private Config config;

    // Hardware RenderNode & AGSL shader per drawable instance (API 31+ / 33+).
    private final Object sampleNode; // RenderNode on API 31+
    private final LiquidLensShader lensShader;

    // Contact lighting analytical springs (10 Hz rise, 2 Hz release dissipation).
    private final LiquidSpring contactIntensity = new LiquidSpring(0f);
    private final LiquidSpring contactDissipation = new LiquidSpring(0f);
    private float contactLocalDpX = 0f;
    private float contactLocalDpY = 0f;
    private long lastSpringMs = 0L;
    private boolean pressed = false;

    // Reusable drawing geometry and paints (zero allocations per frame).
    private final RectF boundsF = new RectF();
    private final Path clipPath = new Path();
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint contactPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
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
        this.density = target.getResources().getDisplayMetrics().density;
        this.cornerRadiusPx = Math.max(0f, cornerRadiusPx);
        this.brandTintColor = brandTintColor;
        this.config = config;

        this.sampleNode = (Build.VERSION.SDK_INT >= 31) ? new RenderNode("LiquidGlassSample") : null;
        this.lensShader = (Build.VERSION.SDK_INT >= 33) ? LiquidLensShader.create() : null;

        sheenPaint.setStyle(Paint.Style.STROKE);
        sheenPaint.setStrokeWidth(Math.max(1f, 1.0f * density));
        fillPaint.setStyle(Paint.Style.FILL);
        contactPaint.setStyle(Paint.Style.FILL);
        shadowPaint.setStyle(Paint.Style.STROKE);
    }

    void updateConfig(Config nextConfig, LiquidBackdropHost host) {
        this.config = nextConfig;
        if (host != null) {
            this.backdropHostRef = new WeakReference<>(host);
        }
        cachedW = -1;
        invalidateSelf();
    }

    void onTouch(View view, MotionEvent event) {
        if (config == null || !config.contactLight) {
            return;
        }
        int action = event.getActionMasked();
        float halfW = view.getWidth() * 0.5f;
        float halfH = view.getHeight() * 0.5f;

        if (action == MotionEvent.ACTION_DOWN) {
            contactLocalDpX = (event.getX() - halfW) / density;
            contactLocalDpY = (event.getY() - halfH) / density;
            pressed = true;
            lastSpringMs = SystemClock.uptimeMillis();
            if (config.reducedMotion) {
                contactIntensity.snap(1f);
                contactDissipation.snap(0f);
            } else {
                // Start with 8.33 ms of initial spring rise (matching LiquidDroid architecture.md)
                // so even the very first frame shows contact response.
                contactDissipation.snap(0f);
                contactIntensity.retarget(1f);
                contactIntensity.stepCriticallyDamped(0.00833, 10.0);
            }
            if (config.haptics) {
                try {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                } catch (Throwable ignored) {
                }
            }
            invalidateSelf();
        } else if (action == MotionEvent.ACTION_MOVE && pressed) {
            contactLocalDpX = (event.getX() - halfW) / density;
            contactLocalDpY = (event.getY() - halfH) / density;
            invalidateSelf();
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            pressed = false;
            lastSpringMs = SystemClock.uptimeMillis();
            if (config.reducedMotion) {
                contactIntensity.snap(0f);
                contactDissipation.snap(1f);
            } else {
                contactIntensity.retarget(0f);
                contactDissipation.retarget(1f);
            }
            invalidateSelf();
        }
    }

    @Override
    public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        int w = bounds.width();
        int h = bounds.height();
        if (w <= 0 || h <= 0 || config == null) {
            return;
        }

        // During a parent backdrop capture, avoid sampling ourselves recursively.
        // Paint only a subtle translucent wash so underlying layout stays clean.
        if (LiquidBackdropHost.isRecording()) {
            drawRecordingPlaceholder(canvas, w, h);
            return;
        }

        stepContactSprings();
        ensureGeometry(w, h);

        float opacity = drawableAlpha / 255f;
        boolean reduced = config.reducedTransparency || config.recipe == LiquidDroidPrefs.Recipe.REDUCED;
        if (reduced) {
            drawReducedTransparency(canvas, opacity);
            return;
        }

        boolean drawnHardware = false;
        if (Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated() && sampleNode != null) {
            drawnHardware = drawHardwareGlass(canvas, w, h, opacity);
        }

        if (!drawnHardware) {
            drawOpticalCanvasFallback(canvas, w, h, opacity);
        }

        if (contactIntensity.isActive() || contactDissipation.isActive()) {
            invalidateSelf();
        }
    }

    private void drawRecordingPlaceholder(Canvas canvas, int w, int h) {
        ensureGeometry(w, h);
        // Keep transparent during backdrop capture so content behind floating chrome shines through.
        if (brandTintColor != 0 && role == Role.TINTED_CTA) {
            fillPaint.setColor(withAlpha(brandTintColor, 40));
            canvas.drawPath(clipPath, fillPaint);
        }
    }

    private boolean drawHardwareGlass(Canvas canvas, int w, int h, float opacity) {
        if (Build.VERSION.SDK_INT < 31) {
            return false;
        }
        View target = targetRef.get();
        LiquidBackdropHost host = backdropHostRef != null ? backdropHostRef.get() : null;
        if (target == null || host == null || !host.isReady()) {
            return false;
        }

        RenderNode source = host.ensureRecorded();
        if (source == null || !source.hasDisplayList()) {
            return false;
        }

        float blurDp = resolveBlurDp();
        float blurPx = Math.max(0f, Math.min(48f * density, blurDp * density));
        LiquidBackdropHost.GlassSampleGrid grid = new LiquidBackdropHost.GlassSampleGrid(w, h, blurPx);

        target.getLocationOnScreen(viewScreenPos);
        float offsetX = host.getRootScreenX() - viewScreenPos[0];
        float offsetY = host.getRootScreenY() - viewScreenPos[1];

        RenderNode node = (RenderNode) sampleNode;
        node.setPosition(0, 0, grid.sampleWidth, grid.sampleHeight);
        node.setClipToBounds(true);

        int fallbackBody = resolveSolidBodyColor();
        RecordingCanvas rc = node.beginRecording(grid.sampleWidth, grid.sampleHeight);
        try {
            rc.drawColor(fallbackBody);
            float startX = offsetX / grid.step + grid.padGrid;
            float startY = offsetY / grid.step + grid.padGrid;
            rc.save();
            rc.translate(startX, startY);
            rc.scale(1f / grid.step, 1f / grid.step);
            rc.drawRenderNode(source);
            rc.restore();
        } finally {
            node.endRecording();
        }

        boolean useOpticalRefraction = shouldUseOpticalPass();
        float recipeTag = resolveOpticalTag(w, h);
        float veil = resolveVeil();
        int effectiveTint = resolveTintArgb();

        boolean usedAgsl = false;
        if (Build.VERSION.SDK_INT >= 33 && lensShader != null && useOpticalRefraction) {
            float cornerDp = effectiveCornerRadiusPx(w, h) / density;
            float dpPerGrid = grid.step / density;
            boolean wideScatter = (config.quality == AdaptiveQualityController.Tier.FULL)
                    && (config.recipe == LiquidDroidPrefs.Recipe.CLEAR);
            RenderEffect effect = lensShader.buildRenderEffect(
                    grid.extentWidth,
                    grid.extentHeight,
                    grid.sampleWidth,
                    grid.sampleHeight,
                    grid.padGrid,
                    cornerDp,
                    dpPerGrid,
                    grid.blurGrid,
                    opacity,
                    veil,
                    config.dark,
                    recipeTag,
                    wideScatter,
                    config.refraction,
                    effectiveTint,
                    contactLocalDpX,
                    contactLocalDpY,
                    contactIntensity.position(),
                    contactDissipation.position());
            if (effect != null) {
                node.setRenderEffect(effect);
                usedAgsl = true;
            }
        }

        if (!usedAgsl) {
            if (grid.blurGrid > 0.25f) {
                if (LiquidBackdropHost.RENEW_BLUR_AFTER_RECORDING) {
                    node.setRenderEffect(null);
                }
                node.setRenderEffect(RenderEffect.createBlurEffect(
                        grid.blurGrid, grid.blurGrid, Shader.TileMode.CLAMP));
            } else {
                node.setRenderEffect(null);
            }
        }

        int save = canvas.save();
        try {
            canvas.clipPath(clipPath);
            if (!usedAgsl && config.refraction) {
                // Android 12 optical magnification matching RuneBackdrop.kt (1.025f).
                canvas.scale(1.025f, 1.025f, w * 0.5f, h * 0.5f);
            }
            canvas.scale(grid.step, grid.step);
            canvas.translate(-grid.padGrid, -grid.padGrid);
            canvas.drawRenderNode(node);
        } finally {
            canvas.restoreToCount(save);
        }

        if (!usedAgsl) {
            // Apply LiquidDroid calibrated body tint + directional sheen stroke + contact light over blur.
            int tintColor = (effectiveTint != 0)
                    ? withAlpha(effectiveTint, Math.round(Color.alpha(effectiveTint) * opacity))
                    : withAlpha(resolveSolidBodyColor(), Math.round(veil * 255f * opacity));
            fillPaint.setColor(tintColor);
            canvas.drawPath(clipPath, fillPaint);
            drawContactGlowCanvas(canvas, w, h, opacity);
            drawDirectionalSheenStroke(canvas, opacity);
        } else {
            // Subtle crisp hairline over AGSL lens so light glass remains defined over bright scenes.
            drawSubtleRimPolish(canvas, opacity);
        }

        return true;
    }

    private void drawOpticalCanvasFallback(Canvas canvas, int w, int h, float opacity) {
        float veil = resolveVeil();
        float bodyAlpha = Math.max(veil, config.dark ? 0.72f : 0.78f) * opacity;
        int baseColor = (brandTintColor != 0 && config.adaptiveColor && role == Role.TINTED_CTA)
                ? brandTintColor
                : resolveSolidBodyColor();

        fillPaint.setColor(withAlpha(baseColor, Math.round(bodyAlpha * 255f)));
        canvas.drawPath(clipPath, fillPaint);

        // Top meniscus sheen & bottom bounce gradient.
        int topGlow = Color.argb(Math.round((config.dark ? 28 : 72) * opacity), 255, 255, 255);
        int midClear = Color.argb(0, 255, 255, 255);
        int botGlow = Color.argb(Math.round((config.dark ? 14 : 26) * opacity), 255, 255, 255);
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
        fillPaint.setColor(withAlpha(body, Math.round(255f * opacity)));
        canvas.drawPath(clipPath, fillPaint);

        int ink = config.dark ? 0xFFFAFBFF : 0xFF0A0A0C;
        sheenPaint.setShader(null);
        sheenPaint.setStrokeWidth(Math.max(1f, 0.7f * density));
        sheenPaint.setColor(withAlpha(ink, Math.round(0.13f * 255f * opacity)));
        canvas.drawPath(clipPath, sheenPaint);
    }

    /**
     * Exact directional sheen stroke from LiquidDroid's RuneBackdrop.kt:
     * 0.0 -> White 38%, 0.36 -> White 8%, 0.70 -> Black 5.5%, 1.0 -> White 22%.
     */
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
        float edgeAlpha = (config.dark ? 0.14f : 0.32f) * opacity;
        sheenPaint.setStrokeWidth(Math.max(0.75f, 0.75f * density));
        sheenPaint.setShader(null);
        sheenPaint.setColor(Color.argb(Math.round(edgeAlpha * 255f), 255, 255, 255));
        canvas.drawPath(clipPath, sheenPaint);
    }

    private void drawContactGlowCanvas(Canvas canvas, int w, int h, float opacity) {
        float spot = contactIntensity.position();
        if (spot <= 0.01f) {
            return;
        }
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
        if (config.recipe == LiquidDroidPrefs.Recipe.FROSTED) {
            return false;
        }
        if (config.quality == AdaptiveQualityController.Tier.FROSTED) {
            return false;
        }
        if (config.recipe == LiquidDroidPrefs.Recipe.PANEL
                && config.quality == AdaptiveQualityController.Tier.BALANCED) {
            return false;
        }
        return true;
    }

    /**
     * LiquidDroid calibrated blur sigma in logical dp from material.rs::Material::diffusion,
     * modulated by the user's diffusion slider (0.5 = 1.0x reference calibration).
     */
    private float resolveBlurDp() {
        float baseDp;
        if (role == Role.CONTROL_PILL || role == Role.TINTED_CTA) {
            baseDp = 3.5f;
        } else if (config.recipe == LiquidDroidPrefs.Recipe.CLEAR) {
            baseDp = (role == Role.DIALOG_SHEET || role == Role.CHROME_BAR) ? 1.45f : 0.78f;
        } else if (config.recipe == LiquidDroidPrefs.Recipe.PANEL || role == Role.DIALOG_SHEET) {
            baseDp = 12.0f;
        } else {
            baseDp = 12.25f;
        }
        // Diffusion 0..1 maps to 0.25x .. 2.0x around 0.5 -> 1.0x.
        float scale = 0.25f + config.diffusion * 1.5f;
        return baseDp * scale;
    }

    /**
     * LiquidDroid calibrated veil values from material.rs::make_material.
     */
    private float resolveVeil() {
        if (config.recipe == LiquidDroidPrefs.Recipe.CLEAR) {
            return 0.025f;
        }
        if (config.recipe == LiquidDroidPrefs.Recipe.PANEL || role == Role.DIALOG_SHEET) {
            return config.dark ? 0.79f : 0.72f;
        }
        boolean thin = (role == Role.CONTROL_PILL || role == Role.TINTED_CTA);
        if (config.dark) {
            return thin ? 0.28f : 0.34f;
        }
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
        if (brandTintColor == 0 || !config.adaptiveColor) {
            return 0;
        }
        if (role == Role.TINTED_CTA) {
            return withAlpha(brandTintColor, 218); // ~0.86 lift matching lens.wgsl tinted path
        }
        return 0;
    }

    private int resolveSolidBodyColor() {
        // Exact LiquidDroid body colors from material.rs: #1C1C1E dark, #FFFFFF light.
        return config.dark ? 0xFF1C1C1E : 0xFFFFFFFF;
    }

    private float effectiveCornerRadiusPx(int w, int h) {
        float maxR = Math.min(w, h) * 0.5f;
        if (cornerRadiusPx > 0.5f) {
            return Math.min(cornerRadiusPx, maxR);
        }
        if (role == Role.CONTROL_PILL || role == Role.TINTED_CTA) {
            return maxR;
        }
        if (role == Role.DIALOG_SHEET) {
            return Math.min(28f * density, maxR);
        }
        if (role == Role.CHROME_BAR) {
            return Math.min(24f * density, maxR);
        }
        return Math.min(20f * density, maxR);
    }

    private void ensureGeometry(int w, int h) {
        if (cachedW == w && cachedH == h) {
            return;
        }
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
        if (bounds.isEmpty()) {
            return;
        }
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
