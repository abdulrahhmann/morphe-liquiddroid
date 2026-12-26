package app.liquiddroid.morphe.extension;

import android.graphics.Canvas;
import android.graphics.RecordingCanvas;
import android.graphics.RenderNode;
import android.os.Build;
import android.os.SystemClock;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;

/**
 * Live hardware-accelerated window backdrop capture host (Android 12+ / API 31+),
 * combining LiquidDroid's RuneBackdrop GlassSample downsampled grid with re-entry-safe
 * RenderNode display list recording.
 *
 * - Captures the host Activity's content view into a RenderNode without pixel readback.
 * - Uses a recording depth guard so glass surfaces never sample themselves recursively.
 * - Skips SurfaceView / TextureView subtrees so video and camera layers never turn black.
 * - Shares a single per-frame recorded backdrop across all glass views in the window
 *   (and any dialogs/popups floating over the resumed Activity!).
 */
final class LiquidBackdropHost {

    /**
     * LiquidDroid's GlassSample downsampled grid calculation from RuneBackdrop.kt.
     * Keeps a fine 1x grid for Clear glass, 2x for medium blur (>= 8px), 3x for strong blur (>= 24px).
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

    /**
     * Android 12.0 (API 31) can cache an old blurred RenderNode until its RenderEffect is re-applied.
     */
    static final boolean RENEW_BLUR_AFTER_RECORDING = (Build.VERSION.SDK_INT == 31);

    private static final long MIN_CAPTURE_INTERVAL_MS = 16L;

    private static int recordingDepth = 0;

    private final WeakReference<View> rootRef;
    private final Object sourceNode; // RenderNode on API 31+
    private final int[] rootScreenPos = new int[2];
    private long lastCaptureMs = 0L;
    private boolean dirty = true;
    private int recordedWidth = 0;
    private int recordedHeight = 0;

    LiquidBackdropHost(View rootView) {
        this.rootRef = new WeakReference<>(rootView);
        this.sourceNode = (Build.VERSION.SDK_INT >= 31) ? new RenderNode("LiquidDroidBackdrop") : null;
    }

    static boolean isRecording() {
        return recordingDepth > 0;
    }

    void markDirty() {
        dirty = true;
    }

    boolean isReady() {
        return sourceNode != null && Build.VERSION.SDK_INT >= 31;
    }

    int getRootScreenX() {
        return rootScreenPos[0];
    }

    int getRootScreenY() {
        return rootScreenPos[1];
    }

    /**
     * Ensures the root backdrop RenderNode is up to date for the current frame.
     * Returns the RenderNode on API 31+ or null if unavailable / currently recording.
     */
    RenderNode ensureRecorded() {
        if (Build.VERSION.SDK_INT < 31 || sourceNode == null || recordingDepth > 0) {
            return null;
        }
        View root = rootRef.get();
        if (root == null || !root.isAttachedToWindow()) {
            return null;
        }
        int w = root.getWidth();
        int h = root.getHeight();
        if (w <= 0 || h <= 0) {
            return null;
        }

        RenderNode node = (RenderNode) sourceNode;
        long now = SystemClock.uptimeMillis();
        boolean needsRecord = dirty || !node.hasDisplayList()
                || w != recordedWidth || h != recordedHeight
                || (now - lastCaptureMs) >= MIN_CAPTURE_INTERVAL_MS;

        if (!needsRecord) {
            return node;
        }

        recordingDepth++;
        try {
            root.getLocationOnScreen(rootScreenPos);
            node.setPosition(0, 0, w, h);
            RecordingCanvas rc = node.beginRecording(w, h);
            try {
                drawSkippingSurfaces(rc, root);
            } finally {
                node.endRecording();
            }
            recordedWidth = w;
            recordedHeight = h;
            lastCaptureMs = now;
            dirty = false;
            return node;
        } catch (Throwable ignored) {
            return null;
        } finally {
            recordingDepth--;
        }
    }

    void release() {
        if (Build.VERSION.SDK_INT >= 31 && sourceNode != null) {
            try {
                ((RenderNode) sourceNode).discardDisplayList();
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isExternalSurface(View view) {
        return view instanceof SurfaceView || view instanceof TextureView;
    }

    private static boolean containsExternalSurface(View view, int depth) {
        if (view == null || depth > 14) return false;
        if (isExternalSurface(view)) return true;
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                View child = vg.getChildAt(i);
                if (child != null && child.getVisibility() == View.VISIBLE
                        && containsExternalSurface(child, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void drawSkippingSurfaces(Canvas canvas, View view) {
        if (view == null || view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0.001f) {
            return;
        }
        if (isExternalSurface(view)) {
            return;
        }
        if (!(view instanceof ViewGroup) || !containsExternalSurface(view, 0)) {
            view.draw(canvas);
            return;
        }
        // Container holds a SurfaceView/TextureView: draw background and non-surface children safely.
        if (view.getBackground() != null) {
            view.getBackground().draw(canvas);
        }
        ViewGroup vg = (ViewGroup) view;
        int count = vg.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = vg.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE || isExternalSurface(child)) {
                continue;
            }
            int save = canvas.save();
            canvas.translate(child.getLeft() - view.getScrollX() + child.getTranslationX(),
                    child.getTop() - view.getScrollY() + child.getTranslationY());
            drawSkippingSurfaces(canvas, child);
            canvas.restoreToCount(save);
        }
    }
}
