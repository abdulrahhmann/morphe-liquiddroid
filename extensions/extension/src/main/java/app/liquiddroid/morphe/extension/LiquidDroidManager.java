package app.liquiddroid.morphe.extension;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableWrapper;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.ActionMode;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SearchEvent;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.webkit.WebView;
import android.widget.AdapterView;
import android.widget.AutoCompleteTextView;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.SearchView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.VideoView;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Universal LiquidDroid Glass lifecycle & view-hierarchy orchestrator.
 *
 * - Auto-attaches to every Activity via Application.ActivityLifecycleCallbacks.
 * - Hosts a live per-Activity LiquidBackdropHost (RenderNode capture on API 31+).
 * - Transforms chrome bars, cards, list items, buttons, FABs, inputs, dialogs,
 *   bottom sheets, and popup windows into authentic LiquidDroid optical surfaces.
 * - Hooks dynamic children (RecyclerView / AdapterView) via chained OnHierarchyChangeListener
 *   and preserves every app's existing OnTouchListener & original background for clean restore.
 * - Monitors Android FrameMetrics with LiquidDroid's AdaptiveQualityController and optional FPS meter.
 */
final class LiquidDroidManager {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final AtomicBoolean HIDDEN_API_READY = new AtomicBoolean(false);

    private static final long LAYOUT_DEBOUNCE_MS = 160L;
    private static final int MAX_TRAVERSAL_DEPTH = 26;

    private static final WeakHashMap<Activity, ActivityGlassState> ACTIVITY_STATES = new WeakHashMap<>();
    private static final WeakHashMap<View, SavedViewState> SAVED_VIEWS = new WeakHashMap<>();
    private static final WeakHashMap<ViewGroup, Boolean> HOOKED_CONTAINERS = new WeakHashMap<>();

    private static WeakReference<Activity> activeActivityRef = new WeakReference<>(null);

    private LiquidDroidManager() {
    }

    static void install(Application application) {
        if (application == null || !INSTALLED.compareAndSet(false, true)) {
            return;
        }
        ensureHiddenApiAccess();

        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                attachActivity(activity);
            }

            @Override
            public void onActivityStarted(Activity activity) {
                refreshActivity(activity, false);
            }

            @Override
            public void onActivityResumed(Activity activity) {
                activeActivityRef = new WeakReference<>(activity);
                ActivityGlassState state = ACTIVITY_STATES.get(activity);
                if (state != null) {
                    state.onResumed();
                }
                refreshActivity(activity, false);
            }

            @Override
            public void onActivityPaused(Activity activity) {
                ActivityGlassState state = ACTIVITY_STATES.get(activity);
                if (state != null) {
                    state.onPaused();
                }
            }

            @Override
            public void onActivityStopped(Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
                ActivityGlassState state = ACTIVITY_STATES.remove(activity);
                if (state != null) {
                    state.detach();
                }
            }
        });
    }

    static LiquidGlassDrawable.Config buildConfig(Activity activity, AdaptiveQualityController controller) {
        LiquidDroidPrefs.Recipe recipe = LiquidDroidPrefs.getRecipe(activity);
        LiquidDroidPrefs.QualityMode mode = LiquidDroidPrefs.getQualityMode(activity);
        AdaptiveQualityController.Tier tier = (controller != null)
                ? controller.effectiveTier(mode)
                : AdaptiveQualityController.Tier.BALANCED;
        boolean dark = LiquidDroidPrefs.isDarkMode(activity);
        boolean refraction = LiquidDroidPrefs.isRefractionEnabled(activity);
        boolean adaptiveColor = LiquidDroidPrefs.isAdaptiveColorEnabled(activity);
        float diffusion = LiquidDroidPrefs.getDiffusion(activity);
        boolean contactLight = LiquidDroidPrefs.isContactLightEnabled(activity);
        boolean haptics = LiquidDroidPrefs.isHapticsEnabled(activity);
        boolean reducedTransparency = LiquidDroidPrefs.isSystemReducedTransparency(activity);
        boolean reducedMotion = LiquidDroidPrefs.isSystemReducedMotion(activity);

        return new LiquidGlassDrawable.Config(
                recipe,
                tier,
                dark,
                refraction,
                adaptiveColor,
                diffusion,
                contactLight,
                haptics,
                reducedTransparency,
                reducedMotion);
    }

    private static void attachActivity(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        ActivityGlassState existing = ACTIVITY_STATES.get(activity);
        if (existing != null) {
            return;
        }
        ActivityGlassState state = new ActivityGlassState(activity);
        ACTIVITY_STATES.put(activity, state);
        state.attach();
    }

    private static void refreshActivity(Activity activity, boolean forceReapply) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        ActivityGlassState state = ACTIVITY_STATES.get(activity);
        if (state == null) {
            attachActivity(activity);
            state = ACTIVITY_STATES.get(activity);
        }
        if (state != null) {
            state.scheduleApply(forceReapply);
        }
    }

    private static void ensureHiddenApiAccess() {
        if (!HIDDEN_API_READY.compareAndSet(false, true)) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("");
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Per-Activity controller holding the backdrop host, adaptive quality monitor,
     * FPS overlay, floating mixer pill, and debounced hierarchy sweep.
     */
    private static final class ActivityGlassState {
        private final WeakReference<Activity> activityRef;
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final AdaptiveQualityController qualityController = new AdaptiveQualityController();
        private final LiquidFpsOverlay fpsOverlay = new LiquidFpsOverlay();

        private LiquidBackdropHost backdropHost;
        private View floatingPill;
        private ViewTreeObserver.OnGlobalLayoutListener layoutListener;
        private ViewTreeObserver.OnPreDrawListener preDrawListener;
        private long lastApplyMs = 0L;
        private boolean applyScheduled = false;
        private boolean pendingForce = false;

        private final Runnable applyRunnable = () -> {
            applyScheduled = false;
            boolean force = pendingForce;
            pendingForce = false;
            applyNow(force);
        };

        ActivityGlassState(Activity activity) {
            this.activityRef = new WeakReference<>(activity);
        }

        void attach() {
            Activity activity = activityRef.get();
            if (activity == null) return;
            Window window = activity.getWindow();
            if (window == null) return;

            wrapWindowCallback(window, activity);

            View decor = window.getDecorView();
            if (decor == null) return;
            View content = decor.findViewById(android.R.id.content);
            backdropHost = new LiquidBackdropHost(content != null ? content : decor);

            layoutListener = () -> {
                if (backdropHost != null) {
                    backdropHost.markDirty();
                }
                scheduleApply(false);
            };
            preDrawListener = () -> {
                if (backdropHost != null) {
                    backdropHost.markDirty();
                }
                return true;
            };

            try {
                ViewTreeObserver vto = decor.getViewTreeObserver();
                if (vto != null && vto.isAlive()) {
                    vto.addOnGlobalLayoutListener(layoutListener);
                    vto.addOnPreDrawListener(preDrawListener);
                }
            } catch (Throwable ignored) {
            }

            decor.post(() -> {
                Activity a = activityRef.get();
                if (a != null && !a.isFinishing() && !a.isDestroyed()) {
                    onResumed();
                    applyNow(true);
                }
            });
        }

        void onResumed() {
            Activity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

            qualityController.attach(activity, handler, new AdaptiveQualityController.Listener() {
                @Override
                public void onEffectiveTierChanged(AdaptiveQualityController.Tier newTier) {
                    fpsOverlay.setTier(newTier);
                    if (LiquidDroidPrefs.getQualityMode(activity) == LiquidDroidPrefs.QualityMode.AUTOMATIC) {
                        scheduleApply(true);
                    }
                }

                @Override
                public void onFrameDrawn(long nowNanos) {
                    fpsOverlay.recordFrame(nowNanos);
                }
            });

            updateFpsOverlay(activity);
        }

        void onPaused() {
            qualityController.detach();
            fpsOverlay.dismiss();
        }

        void detach() {
            handler.removeCallbacks(applyRunnable);
            qualityController.detach();
            fpsOverlay.dismiss();

            Activity activity = activityRef.get();
            if (activity != null && activity.getWindow() != null) {
                View decor = activity.getWindow().getDecorView();
                if (decor != null) {
                    try {
                        ViewTreeObserver vto = decor.getViewTreeObserver();
                        if (vto != null && vto.isAlive()) {
                            if (layoutListener != null) vto.removeOnGlobalLayoutListener(layoutListener);
                            if (preDrawListener != null) vto.removeOnPreDrawListener(preDrawListener);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            removeFloatingPill();
            if (backdropHost != null) {
                backdropHost.release();
                backdropHost = null;
            }
        }

        void scheduleApply(boolean force) {
            if (force) {
                pendingForce = true;
            }
            if (applyScheduled) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            long delay = force ? 0L : Math.max(0L, LAYOUT_DEBOUNCE_MS - (now - lastApplyMs));
            applyScheduled = true;
            handler.postDelayed(applyRunnable, delay);
        }

        private void applyNow(boolean force) {
            Activity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            Window window = activity.getWindow();
            if (window == null) return;
            View decor = window.getDecorView();
            if (decor == null) return;

            lastApplyMs = SystemClock.uptimeMillis();
            boolean enabled = LiquidDroidPrefs.isEnabled(activity);
            LiquidGlassDrawable.Config cfg = buildConfig(activity, qualityController);

            updateFpsOverlay(activity);
            updateFloatingPill(activity, decor, cfg);

            if (!enabled) {
                restoreHierarchy(decor, 0);
                applyToSecondaryWindows(activity, null, false);
                return;
            }

            configureTranslucentSystemBars(window, cfg.dark);
            View content = decor.findViewById(android.R.id.content);
            View root = (content != null) ? content : decor;
            applyToHierarchy(root, backdropHost, cfg, false, 0, force);
            applyToSecondaryWindows(activity, cfg, force);
        }

        private void updateFpsOverlay(Activity activity) {
            fpsOverlay.setTier(qualityController.effectiveTier(LiquidDroidPrefs.getQualityMode(activity)));
            if (LiquidDroidPrefs.isShowFps(activity)) {
                fpsOverlay.show(activity);
            } else {
                fpsOverlay.dismiss();
            }
        }

        private void updateFloatingPill(Activity activity, View decor, LiquidGlassDrawable.Config cfg) {
            boolean showPill = LiquidDroidPrefs.isShowMixerPill(activity);
            if (!showPill) {
                removeFloatingPill();
                return;
            }
            if (!(decor instanceof ViewGroup)) {
                return;
            }
            ViewGroup decorGroup = (ViewGroup) decor;
            if (floatingPill != null && floatingPill.getParent() == decorGroup) {
                Drawable bg = floatingPill.getBackground();
                if (bg instanceof LiquidGlassDrawable) {
                    ((LiquidGlassDrawable) bg).updateConfig(cfg, backdropHost);
                }
                if (floatingPill instanceof TextView) {
                    ((TextView) floatingPill).setTextColor(cfg.dark ? 0xFFFAFBFF : 0xFF0A0A0C);
                }
                return;
            }
            removeFloatingPill();
            floatingPill = LiquidMixerOverlay.createFloatingPill(
                    activity,
                    backdropHost,
                    cfg,
                    () -> openMixer(activity));
            try {
                decorGroup.addView(floatingPill);
            } catch (Throwable ignored) {
                floatingPill = null;
            }
        }

        private void removeFloatingPill() {
            if (floatingPill != null) {
                ViewParent parent = floatingPill.getParent();
                if (parent instanceof ViewGroup) {
                    try {
                        ((ViewGroup) parent).removeView(floatingPill);
                    } catch (Throwable ignored) {
                    }
                }
                floatingPill = null;
            }
        }

        private void openMixer(Activity activity) {
            LiquidMixerOverlay.showMixerDialog(
                    activity,
                    backdropHost,
                    qualityController,
                    () -> scheduleApply(true));
        }

        private void wrapWindowCallback(Window window, Activity activity) {
            Window.Callback original = window.getCallback();
            if (original == null || original instanceof LiquidWindowCallback) {
                return;
            }
            window.setCallback(new LiquidWindowCallback(original, () -> openMixer(activity), () -> scheduleApply(false)));
        }
    }

    /**
     * Transparent Window.Callback wrapper:
     * - Detects 3-finger tap anywhere to open the LiquidDroid Mixer even when the pill is hidden.
     * - Triggers a secondary-window glass sweep when window focus changes (Dialog / Popup opens).
     */
    private static final class LiquidWindowCallback implements Window.Callback {
        private final Window.Callback delegate;
        private final Runnable onThreeFingerTap;
        private final Runnable onFocusChanged;
        private long threeFingerDownMs = 0L;
        private boolean triggeredForGesture = false;

        LiquidWindowCallback(Window.Callback delegate, Runnable onThreeFingerTap, Runnable onFocusChanged) {
            this.delegate = delegate;
            this.onThreeFingerTap = onThreeFingerTap;
            this.onFocusChanged = onFocusChanged;
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            try {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_POINTER_DOWN && event.getPointerCount() == 3) {
                    threeFingerDownMs = SystemClock.uptimeMillis();
                    triggeredForGesture = false;
                } else if (action == MotionEvent.ACTION_POINTER_UP && event.getPointerCount() == 3
                        && !triggeredForGesture) {
                    long dt = SystemClock.uptimeMillis() - threeFingerDownMs;
                    if (dt > 0L && dt < 450L) {
                        triggeredForGesture = true;
                        onThreeFingerTap.run();
                    }
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    triggeredForGesture = false;
                }
            } catch (Throwable ignored) {
            }
            return delegate.dispatchTouchEvent(event);
        }

        @Override
        public void onWindowFocusChanged(boolean hasFocus) {
            delegate.onWindowFocusChanged(hasFocus);
            onFocusChanged.run();
        }

        @Override public boolean dispatchKeyEvent(KeyEvent e) { return delegate.dispatchKeyEvent(e); }
        @Override public boolean dispatchKeyShortcutEvent(KeyEvent e) { return delegate.dispatchKeyShortcutEvent(e); }
        @Override public boolean dispatchTrackballEvent(MotionEvent e) { return delegate.dispatchTrackballEvent(e); }
        @Override public boolean dispatchGenericMotionEvent(MotionEvent e) { return delegate.dispatchGenericMotionEvent(e); }
        @Override public boolean dispatchPopulateAccessibilityEvent(AccessibilityEvent e) { return delegate.dispatchPopulateAccessibilityEvent(e); }
        @Override public View onCreatePanelView(int f) { return delegate.onCreatePanelView(f); }
        @Override public boolean onCreatePanelMenu(int f, Menu m) { return delegate.onCreatePanelMenu(f, m); }
        @Override public boolean onPreparePanel(int f, View v, Menu m) { return delegate.onPreparePanel(f, v, m); }
        @Override public boolean onMenuOpened(int f, Menu m) { return delegate.onMenuOpened(f, m); }
        @Override public boolean onMenuItemSelected(int f, MenuItem i) { return delegate.onMenuItemSelected(f, i); }
        @Override public void onWindowAttributesChanged(WindowManager.LayoutParams a) { delegate.onWindowAttributesChanged(a); }
        @Override public void onContentChanged() { delegate.onContentChanged(); }
        @Override public void onAttachedToWindow() { delegate.onAttachedToWindow(); }
        @Override public void onDetachedFromWindow() { delegate.onDetachedFromWindow(); }
        @Override public void onPanelClosed(int f, Menu m) { delegate.onPanelClosed(f, m); }
        @Override public boolean onSearchRequested() { return delegate.onSearchRequested(); }
        @Override public boolean onSearchRequested(SearchEvent e) { return delegate.onSearchRequested(e); }
        @Override public ActionMode onWindowStartingActionMode(ActionMode.Callback c) { return delegate.onWindowStartingActionMode(c); }
        @Override public ActionMode onWindowStartingActionMode(ActionMode.Callback c, int t) { return delegate.onWindowStartingActionMode(c, t); }
        @Override public void onActionModeStarted(ActionMode m) { delegate.onActionModeStarted(m); }
        @Override public void onActionModeFinished(ActionMode m) { delegate.onActionModeFinished(m); }
    }

    private static void configureTranslucentSystemBars(Window window, boolean dark) {
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            //noinspection deprecation
            window.setStatusBarColor(Color.TRANSPARENT);
            //noinspection deprecation
            window.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 29) {
                window.setNavigationBarContrastEnforced(false);
                window.setStatusBarContrastEnforced(false);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                View decor = window.getDecorView();
                if (decor != null && decor.getWindowInsetsController() != null) {
                    int flags = dark ? 0
                            : (android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    decor.getWindowInsetsController().setSystemBarsAppearance(
                            flags,
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Discovers secondary windows (AlertDialog, BottomSheetDialog, PopupWindow, dropdown menus)
     * via WindowManagerGlobal so floating menus also receive LiquidDroid optical glass.
     */
    private static void applyToSecondaryWindows(
            Activity activity,
            LiquidGlassDrawable.Config config,
            boolean force
    ) {
        try {
            Class<?> wmgClass = Class.forName("android.view.WindowManagerGlobal");
            Method getInstance = wmgClass.getMethod("getInstance");
            Object wmg = getInstance.invoke(null);
            if (wmg == null) return;

            Field viewsField = wmgClass.getDeclaredField("mViews");
            viewsField.setAccessible(true);
            Object rawViews = viewsField.get(wmg);
            if (!(rawViews instanceof List<?>)) return;

            View activityDecor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
            ActivityGlassState state = ACTIVITY_STATES.get(activity);
            LiquidBackdropHost sharedHost = state != null ? state.backdropHost : null;

            List<?> roots = (List<?>) rawViews;
            for (int i = 0; i < roots.size(); i++) {
                Object obj = roots.get(i);
                if (!(obj instanceof View)) continue;
                View root = (View) obj;
                if (root == activityDecor || isMixerInternal(root)) continue;

                if (config == null) {
                    restoreHierarchy(root, 0);
                } else {
                    applyToHierarchy(root, sharedHost, config, true, 0, force);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void applyToHierarchy(
            View view,
            LiquidBackdropHost host,
            LiquidGlassDrawable.Config config,
            boolean insideSecondaryWindow,
            int depth,
            boolean force
    ) {
        if (view == null || depth > MAX_TRAVERSAL_DEPTH || isMixerInternal(view)) {
            return;
        }
        if (isMediaOrExcludedView(view)) {
            return;
        }

        boolean appliedHere = false;
        LiquidGlassDrawable.Role role = classifyView(view, insideSecondaryWindow);
        if (role != null) {
            applyGlassToView(view, host, role, config, force);
            appliedHere = true;
        }

        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            hookDynamicChildrenIfNeeded(vg);
            int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                View child = vg.getChildAt(i);
                if (child == null) continue;
                // Avoid double-stacking optical glass directly on plain wrappers inside an already-glassy card,
                // while still allowing distinct interactive controls inside bars/sheets to get glass!
                if (appliedHere && isPlainLayoutContainer(child) && !isChromeView(child)) {
                    for (int j = 0; j < ((ViewGroup) child).getChildCount(); j++) {
                        applyToHierarchy(((ViewGroup) child).getChildAt(j), host, config,
                                insideSecondaryWindow, depth + 2, force);
                    }
                } else {
                    applyToHierarchy(child, host, config, insideSecondaryWindow, depth + 1, force);
                }
            }
        }
    }

    private static void hookDynamicChildrenIfNeeded(ViewGroup vg) {
        if (HOOKED_CONTAINERS.containsKey(vg)) {
            return;
        }
        String name = vg.getClass().getName();
        boolean isDynamicList = (vg instanceof AdapterView)
                || name.contains("RecyclerView")
                || name.contains("ViewPager")
                || name.contains("ChipGroup")
                || name.contains("TabLayout");
        if (!isDynamicList) {
            return;
        }
        HOOKED_CONTAINERS.put(vg, Boolean.TRUE);
        ViewGroup.OnHierarchyChangeListener existing = readHierarchyChangeListener(vg);
        vg.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
            @Override
            public void onChildViewAdded(View parent, View child) {
                if (existing != null) existing.onChildViewAdded(parent, child);
                Activity act = activeActivityRef.get();
                if (act != null && LiquidDroidPrefs.isEnabled(act)) {
                    ActivityGlassState state = ACTIVITY_STATES.get(act);
                    if (state != null) {
                        LiquidGlassDrawable.Config cfg = buildConfig(act, state.qualityController);
                        applyToHierarchy(child, state.backdropHost, cfg, false, 0, false);
                    }
                }
            }

            @Override
            public void onChildViewRemoved(View parent, View child) {
                if (existing != null) existing.onChildViewRemoved(parent, child);
            }
        });
    }

    private static void applyGlassToView(
            View view,
            LiquidBackdropHost host,
            LiquidGlassDrawable.Role role,
            LiquidGlassDrawable.Config config,
            boolean force
    ) {
        Drawable currentBg = view.getBackground();
        if (currentBg instanceof LiquidGlassDrawable) {
            ((LiquidGlassDrawable) currentBg).updateConfig(config, host);
            return;
        }

        SavedViewState saved = SAVED_VIEWS.get(view);
        if (saved == null) {
            saved = new SavedViewState(
                    currentBg,
                    view.getBackgroundTintList(),
                    view.getPaddingLeft(),
                    view.getPaddingTop(),
                    view.getPaddingRight(),
                    view.getPaddingBottom(),
                    readOnTouchListener(view));
            SAVED_VIEWS.put(view, saved);
        } else if (!force) {
            return;
        }

        float cornerRadius = extractCornerRadius(saved.originalBackground, view);
        int brandColor = (role == LiquidGlassDrawable.Role.TINTED_CTA)
                ? extractBrandColor(saved.originalBackground, saved.originalTintList)
                : 0;

        LiquidGlassDrawable glass = new LiquidGlassDrawable(
                view, host, role, cornerRadius, brandColor, config);

        // Preserve original padding when replacing background Drawable.
        view.setBackgroundTintList(null);
        view.setBackground(glass);
        view.setPadding(saved.padL, saved.padT, saved.padR, saved.padB);

        // Chain non-intrusive touch listener for LiquidDroid spring contact lighting.
        if (role == LiquidGlassDrawable.Role.CONTROL_PILL
                || role == LiquidGlassDrawable.Role.TINTED_CTA
                || role == LiquidGlassDrawable.Role.PANEL_CARD
                || view.isClickable()) {
            View.OnTouchListener origTouch = saved.originalTouchListener;
            view.setOnTouchListener((v, event) -> {
                glass.onTouch(v, event);
                return origTouch != null && origTouch.onTouch(v, event);
            });
        }
    }

    private static void restoreHierarchy(View view, int depth) {
        if (view == null || depth > MAX_TRAVERSAL_DEPTH || isMixerInternal(view)) {
            return;
        }
        SavedViewState saved = SAVED_VIEWS.remove(view);
        if (saved != null) {
            try {
                view.setBackground(saved.originalBackground);
                view.setBackgroundTintList(saved.originalTintList);
                view.setPadding(saved.padL, saved.padT, saved.padR, saved.padB);
                view.setOnTouchListener(saved.originalTouchListener);
            } catch (Throwable ignored) {
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                restoreHierarchy(vg.getChildAt(i), depth + 1);
            }
        }
    }

    private static LiquidGlassDrawable.Role classifyView(View view, boolean insideSecondaryWindow) {
        if (view.getVisibility() != View.VISIBLE) {
            return null;
        }
        String className = view.getClass().getName();
        String simple = view.getClass().getSimpleName();

        // 1. Secondary window sheets, dialogs, and popup menus.
        if (insideSecondaryWindow) {
            if (hasOpaqueOrRoundedBackground(view) || className.contains("AlertDialogLayout")
                    || className.contains("BottomSheet") || className.contains("PopupBackgroundView")
                    || className.contains("MenuPopup") || simple.contains("DropDown")) {
                return LiquidGlassDrawable.Role.DIALOG_SHEET;
            }
        }

        // 2. Top & bottom navigation chrome (Toolbar, AppBar, BottomNavigation, TabLayout, NavigationView).
        if (isChromeView(view)) {
            return LiquidGlassDrawable.Role.CHROME_BAR;
        }

        // 3. Prominent colored CTAs & FloatingActionButtons -> Tinted Liquid Glass.
        if (className.contains("FloatingActionButton") || className.contains("ExtendedFloatingActionButton")) {
            return LiquidGlassDrawable.Role.TINTED_CTA;
        }

        // 4. Interactive controls: Buttons, Chips, SearchViews, EditTexts.
        if (view instanceof Button && !(view instanceof CheckBox) && !(view instanceof RadioButton)
                && !(view instanceof Switch)) {
            int brand = extractBrandColor(view.getBackground(), view.getBackgroundTintList());
            if (brand != 0 && isVibrantColor(brand)) {
                return LiquidGlassDrawable.Role.TINTED_CTA;
            }
            if (hasVisibleBackground(view)) {
                return LiquidGlassDrawable.Role.CONTROL_PILL;
            }
            return null;
        }
        if (className.contains("Chip") && !(view instanceof ViewGroup)) {
            return LiquidGlassDrawable.Role.CONTROL_PILL;
        }
        if (view instanceof EditText || view instanceof SearchView || view instanceof AutoCompleteTextView
                || className.contains("SearchBar") || className.contains("TextInputLayout")) {
            if (hasVisibleBackground(view)) {
                return LiquidGlassDrawable.Role.CONTROL_PILL;
            }
            return null;
        }

        // 5. Cards, BottomSheets, and elevated surfaces.
        if (className.contains("CardView") || className.contains("BottomSheet")
                || className.contains("Snackbar") || simple.contains("Sheet")) {
            return LiquidGlassDrawable.Role.PANEL_CARD;
        }

        // 6. RecyclerView / ListView items that carry their own visible card background.
        ViewParent parent = view.getParent();
        if (parent != null) {
            String parentName = parent.getClass().getName();
            if ((parent instanceof AdapterView || parentName.contains("RecyclerView"))
                    && hasOpaqueOrRoundedBackground(view)) {
                return LiquidGlassDrawable.Role.PANEL_CARD;
            }
        }

        return null;
    }

    private static boolean isChromeView(View view) {
        String name = view.getClass().getName();
        return name.contains("Toolbar")
                || name.contains("ActionBarContainer")
                || name.contains("AppBarLayout")
                || name.contains("BottomNavigationView")
                || name.contains("NavigationBarView")
                || name.contains("NavigationRailView")
                || name.contains("NavigationView")
                || name.contains("TabLayout")
                || name.contains("BottomAppBar");
    }

    private static boolean isMediaOrExcludedView(View view) {
        if (view instanceof ImageView || view instanceof VideoView
                || view instanceof SurfaceView || view instanceof TextureView
                || view instanceof WebView || view instanceof ProgressBar) {
            return true;
        }
        String name = view.getClass().getName();
        return name.contains("GLSurfaceView")
                || name.contains("PlayerView")
                || name.contains("MapView")
                || name.contains("CameraView")
                || (view instanceof TextView && !(view instanceof Button) && !(view instanceof EditText));
    }

    private static boolean isPlainLayoutContainer(View view) {
        if (!(view instanceof ViewGroup)) return false;
        String name = view.getClass().getName();
        return name.startsWith("android.widget.")
                || name.startsWith("androidx.constraintlayout.")
                || name.startsWith("androidx.coordinatorlayout.");
    }

    private static boolean isMixerInternal(View view) {
        return LiquidMixerOverlay.MIXER_TAG.equals(view.getTag());
    }

    private static boolean hasVisibleBackground(View view) {
        Drawable bg = view.getBackground();
        if (bg == null) return false;
        if (bg instanceof ColorDrawable) {
            return Color.alpha(((ColorDrawable) bg).getColor()) > 18;
        }
        return bg.getOpacity() != android.graphics.PixelFormat.TRANSPARENT || view.getBackgroundTintList() != null;
    }

    private static boolean hasOpaqueOrRoundedBackground(View view) {
        Drawable bg = view.getBackground();
        if (bg == null) return false;
        if (bg instanceof LiquidGlassDrawable) return true;
        if (bg instanceof ColorDrawable) {
            return Color.alpha(((ColorDrawable) bg).getColor()) > 90;
        }
        if (bg instanceof GradientDrawable || bg instanceof RippleDrawable) {
            return true;
        }
        return bg.getClass().getName().contains("MaterialShapeDrawable");
    }

    private static float extractCornerRadius(Drawable drawable, View view) {
        float density = view.getResources().getDisplayMetrics().density;
        Drawable unwrapped = unwrapDrawable(drawable);
        if (unwrapped instanceof GradientDrawable) {
            try {
                if (Build.VERSION.SDK_INT >= 24) {
                    float r = ((GradientDrawable) unwrapped).getCornerRadius();
                    if (r > 0f) return r;
                    float[] radii = ((GradientDrawable) unwrapped).getCornerRadii();
                    if (radii != null && radii.length > 0 && radii[0] > 0f) return radii[0];
                }
            } catch (Throwable ignored) {
            }
        }
        if (unwrapped != null && unwrapped.getClass().getName().contains("MaterialShapeDrawable")) {
            try {
                Method m = unwrapped.getClass().getMethod("getTopLeftCornerResolvedSize");
                Object res = m.invoke(unwrapped);
                if (res instanceof Float && (Float) res > 0f) {
                    return (Float) res;
                }
            } catch (Throwable ignored) {
            }
        }
        if (view.getClass().getName().contains("CardView")) {
            try {
                Method m = view.getClass().getMethod("getRadius");
                Object res = m.invoke(view);
                if (res instanceof Float && (Float) res > 0f) {
                    return (Float) res;
                }
            } catch (Throwable ignored) {
            }
            return 20f * density;
        }
        return 0f;
    }

    private static int extractBrandColor(Drawable drawable, ColorStateList tintList) {
        if (tintList != null) {
            int c = tintList.getDefaultColor();
            if (Color.alpha(c) > 60) return c;
        }
        Drawable unwrapped = unwrapDrawable(drawable);
        if (unwrapped instanceof ColorDrawable) {
            return ((ColorDrawable) unwrapped).getColor();
        }
        if (unwrapped instanceof GradientDrawable && Build.VERSION.SDK_INT >= 24) {
            ColorStateList csl = ((GradientDrawable) unwrapped).getColor();
            if (csl != null) return csl.getDefaultColor();
        }
        if (unwrapped != null && unwrapped.getClass().getName().contains("MaterialShapeDrawable")) {
            try {
                Method m = unwrapped.getClass().getMethod("getFillColor");
                Object res = m.invoke(unwrapped);
                if (res instanceof ColorStateList) {
                    return ((ColorStateList) res).getDefaultColor();
                }
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    private static boolean isVibrantColor(int color) {
        if (Color.alpha(color) < 120) return false;
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        return hsv[1] >= 0.32f && hsv[2] >= 0.22f;
    }

    private static Drawable unwrapDrawable(Drawable d) {
        int guard = 0;
        while (d != null && guard++ < 5) {
            if (d instanceof DrawableWrapper) {
                d = ((DrawableWrapper) d).getDrawable();
            } else if (d instanceof RippleDrawable && ((RippleDrawable) d).getNumberOfLayers() > 0) {
                d = ((RippleDrawable) d).getDrawable(0);
            } else if (d instanceof LayerDrawable && ((LayerDrawable) d).getNumberOfLayers() > 0) {
                d = ((LayerDrawable) d).getDrawable(0);
            } else if (d instanceof StateListDrawable) {
                d = d.getCurrent();
            } else {
                break;
            }
        }
        return d;
    }

    private static View.OnTouchListener readOnTouchListener(View view) {
        try {
            Field liField = View.class.getDeclaredField("mListenerInfo");
            liField.setAccessible(true);
            Object li = liField.get(view);
            if (li == null) return null;
            Field touchField = li.getClass().getDeclaredField("mOnTouchListener");
            touchField.setAccessible(true);
            Object listener = touchField.get(li);
            return (listener instanceof View.OnTouchListener) ? (View.OnTouchListener) listener : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static ViewGroup.OnHierarchyChangeListener readHierarchyChangeListener(ViewGroup vg) {
        try {
            Field f = ViewGroup.class.getDeclaredField("mOnHierarchyChangeListener");
            f.setAccessible(true);
            Object listener = f.get(vg);
            return (listener instanceof ViewGroup.OnHierarchyChangeListener)
                    ? (ViewGroup.OnHierarchyChangeListener) listener : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class SavedViewState {
        final Drawable originalBackground;
        final ColorStateList originalTintList;
        final int padL;
        final int padT;
        final int padR;
        final int padB;
        final View.OnTouchListener originalTouchListener;

        SavedViewState(
                Drawable originalBackground,
                ColorStateList originalTintList,
                int padL,
                int padT,
                int padR,
                int padB,
                View.OnTouchListener originalTouchListener
        ) {
            this.originalBackground = originalBackground;
            this.originalTintList = originalTintList;
            this.padL = padL;
            this.padT = padT;
            this.padR = padR;
            this.padB = padB;
            this.originalTouchListener = originalTouchListener;
        }
    }
}
