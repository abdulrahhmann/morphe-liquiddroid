package app.liquiddroid.morphe.extension;

import android.app.Activity;
import android.app.Application;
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
import android.util.DisplayMetrics;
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
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.ScrollView;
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
 * - Attaches strictly after onActivityResumed() using peekDecorView() (zero startup crashes).
 * - Installs the LiquidDroid procedural/wallpaper window backdrop and clears opaque root/list
 *   fills so floating glass surfaces genuinely refract rich depth behind them.
 * - Enforces single-layer glass hierarchy: once an AppBarLayout/Toolbar/Card receives glass,
 *   inner nested chrome (Toolbar, TabLayout, TabViews) is cleared to transparent instead of
 *   stacking colliding double/triple glass pills.
 * - Cleanly restores every original view & window background when toggled off.
 */
final class LiquidDroidManager {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final AtomicBoolean HIDDEN_API_READY = new AtomicBoolean(false);

    private static final long LAYOUT_DEBOUNCE_MS = 200L;
    private static final int MAX_TRAVERSAL_DEPTH = 24;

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
                // Never touch getDecorView() or Window.Callback before setContentView().
            }

            @Override
            public void onActivityStarted(Activity activity) {
            }

            @Override
            public void onActivityResumed(Activity activity) {
                try {
                    if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    activeActivityRef = new WeakReference<>(activity);
                    ActivityGlassState state = ACTIVITY_STATES.get(activity);
                    if (state == null) {
                        state = new ActivityGlassState(activity);
                        ACTIVITY_STATES.put(activity, state);
                        state.attach();
                    }
                    state.onResumed();
                    state.scheduleApply(false);
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onActivityPaused(Activity activity) {
                try {
                    ActivityGlassState state = ACTIVITY_STATES.get(activity);
                    if (state != null) {
                        state.onPaused();
                    }
                } catch (Throwable ignored) {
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
                try {
                    ActivityGlassState state = ACTIVITY_STATES.remove(activity);
                    if (state != null) {
                        state.detach();
                    }
                } catch (Throwable ignored) {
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

    private static void ensureHiddenApiAccess() {
        if (Build.VERSION.SDK_INT < 28 || !HIDDEN_API_READY.compareAndSet(false, true)) {
            return;
        }
        try {
            HiddenApiBypass.addHiddenApiExemptions("L");
        } catch (Throwable ignored) {
        }
    }

    private static final class ActivityGlassState {
        private final WeakReference<Activity> activityRef;
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final AdaptiveQualityController qualityController = new AdaptiveQualityController();
        private final LiquidFpsOverlay fpsOverlay = new LiquidFpsOverlay();
        private final LiquidBackdropHost backdropHost = new LiquidBackdropHost();

        private Drawable originalWindowBg;
        private boolean savedWindowBg = false;
        private View floatingPill;
        private ViewTreeObserver.OnGlobalLayoutListener layoutListener;
        private long lastApplyMs = 0L;
        private boolean applyScheduled = false;
        private boolean pendingForce = false;
        private boolean attached = false;

        private final Runnable applyRunnable = () -> {
            applyScheduled = false;
            boolean force = pendingForce;
            pendingForce = false;
            try {
                applyNow(force);
            } catch (Throwable ignored) {
            }
        };

        ActivityGlassState(Activity activity) {
            this.activityRef = new WeakReference<>(activity);
        }

        void attach() {
            if (attached) return;
            Activity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            Window window = activity.getWindow();
            if (window == null) return;
            View decor = window.peekDecorView();
            if (decor == null) return;

            attached = true;
            if (!savedWindowBg) {
                originalWindowBg = decor.getBackground();
                savedWindowBg = true;
            }
            wrapWindowCallback(window, activity);

            layoutListener = () -> {
                Activity a = activityRef.get();
                if (a != null && LiquidDroidPrefs.isEnabled(a)) {
                    scheduleApply(false);
                }
            };

            try {
                ViewTreeObserver vto = decor.getViewTreeObserver();
                if (vto != null && vto.isAlive()) {
                    vto.addOnGlobalLayoutListener(layoutListener);
                }
            } catch (Throwable ignored) {
            }

            decor.post(() -> {
                try {
                    Activity a = activityRef.get();
                    if (a != null && !a.isFinishing() && !a.isDestroyed()) {
                        applyNow(true);
                    }
                } catch (Throwable ignored) {
                }
            });
        }

        void onResumed() {
            Activity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            if (!attached) {
                attach();
            }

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
            if (LiquidDroidPrefs.isEnabled(activity)
                    && LiquidDroidPrefs.getBackdrop(activity) == LiquidDroidPrefs.Backdrop.LIVE) {
                handler.postDelayed(() -> {
                    Activity a = activityRef.get();
                    if (a != null && !a.isFinishing() && !a.isDestroyed()) {
                        backdropHost.requestLiveWindowCapture(a, LiquidDroidPrefs.getDiffusion(a), true,
                                () -> invalidateAllGlass(a));
                    }
                }, 140L);
            }
        }

        void onPaused() {
            qualityController.detach();
            fpsOverlay.dismiss();
        }

        void detach() {
            handler.removeCallbacksAndMessages(null);
            qualityController.detach();
            fpsOverlay.dismiss();

            Activity activity = activityRef.get();
            if (activity != null && activity.getWindow() != null) {
                View decor = activity.getWindow().peekDecorView();
                if (decor != null) {
                    try {
                        ViewTreeObserver vto = decor.getViewTreeObserver();
                        if (vto != null && vto.isAlive() && layoutListener != null) {
                            vto.removeOnGlobalLayoutListener(layoutListener);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            removeFloatingPill();
            backdropHost.release();
        }

        void scheduleApply(boolean force) {
            if (force) pendingForce = true;
            if (applyScheduled) return;
            long now = SystemClock.uptimeMillis();
            long delay = force ? 0L : Math.max(0L, LAYOUT_DEBOUNCE_MS - (now - lastApplyMs));
            applyScheduled = true;
            handler.postDelayed(applyRunnable, delay);
        }

        private void applyNow(boolean force) {
            Activity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            Window window = activity.getWindow();
            if (window == null) return;
            View decor = window.peekDecorView();
            if (decor == null || !decor.isAttachedToWindow()) return;

            lastApplyMs = SystemClock.uptimeMillis();
            boolean enabled = LiquidDroidPrefs.isEnabled(activity);
            LiquidGlassDrawable.Config cfg = buildConfig(activity, qualityController);

            updateFpsOverlay(activity);
            updateFloatingPill(activity, decor, cfg);

            if (!enabled) {
                if (savedWindowBg) {
                    window.setBackgroundDrawable(originalWindowBg);
                }
                restoreHierarchy(decor, 0);
                applyToSecondaryWindows(activity, null, false);
                return;
            }

            DisplayMetrics dm = activity.getResources().getDisplayMetrics();
            int screenW = Math.max(decor.getWidth(), dm.widthPixels);
            int screenH = Math.max(decor.getHeight(), dm.heightPixels);
            LiquidDroidPrefs.Backdrop backdropChoice = LiquidDroidPrefs.getBackdrop(activity);
            boolean useLiveMode = (backdropChoice == LiquidDroidPrefs.Backdrop.LIVE);

            backdropHost.ensureReady(activity, backdropChoice, cfg.dark, cfg.diffusion, screenW, screenH,
                    () -> invalidateAllGlass(activity));

            if (useLiveMode) {
                // Keep the host app's real native background intact (no fake wallpaper hijacking).
                if (savedWindowBg) {
                    window.setBackgroundDrawable(originalWindowBg);
                }
            } else {
                Drawable windowBg = backdropHost.createWindowDrawable(activity);
                if (windowBg != null) {
                    window.setBackgroundDrawable(windowBg);
                }
                configureTranslucentSystemBars(window, cfg.dark);
            }

            View content = decor.findViewById(android.R.id.content);
            View root = (content != null) ? content : decor;
            boolean glassListRows = LiquidDroidPrefs.isGlassListRowsEnabled(activity);
            applyToHierarchy(root, backdropHost, cfg, false, false, !useLiveMode, glassListRows, 0, force);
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
            if (!(decor instanceof FrameLayout)) return;
            FrameLayout decorGroup = (FrameLayout) decor;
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
            // Capture a fresh live GPU snapshot of the underlying app right before opening the Mixer!
            if (LiquidDroidPrefs.getBackdrop(activity) == LiquidDroidPrefs.Backdrop.LIVE) {
                backdropHost.requestLiveWindowCapture(activity, LiquidDroidPrefs.getDiffusion(activity), true,
                        () -> invalidateAllGlass(activity));
            }
            LiquidMixerOverlay.showMixerDialog(
                    activity,
                    backdropHost,
                    qualityController,
                    () -> scheduleApply(true));
        }

        private void wrapWindowCallback(Window window, Activity activity) {
            try {
                Window.Callback original = window.getCallback();
                if (original == null || original instanceof LiquidWindowCallback) return;
                window.setCallback(new LiquidWindowCallback(
                        original,
                        () -> openMixer(activity),
                        () -> scheduleApply(false)));
            } catch (Throwable ignored) {
            }
        }
    }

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
            try {
                onFocusChanged.run();
            } catch (Throwable ignored) {
            }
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
                View decor = window.peekDecorView();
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

    private static void invalidateAllGlass(Activity activity) {
        try {
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            if (activity.getWindow() != null) {
                View decor = activity.getWindow().peekDecorView();
                if (decor != null) invalidateGlassTree(decor, 0);
            }
            Class<?> wmgClass = Class.forName("android.view.WindowManagerGlobal");
            Object wmg = wmgClass.getMethod("getInstance").invoke(null);
            if (wmg != null) {
                Field f = wmgClass.getDeclaredField("mViews");
                f.setAccessible(true);
                Object raw = f.get(wmg);
                if (raw instanceof List<?>) {
                    for (Object o : (List<?>) raw) {
                        if (o instanceof View) invalidateGlassTree((View) o, 0);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void invalidateGlassTree(View view, int depth) {
        if (view == null || depth > MAX_TRAVERSAL_DEPTH) return;
        Drawable bg = view.getBackground();
        if (bg instanceof LiquidGlassDrawable) bg.invalidateSelf();
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                invalidateGlassTree(vg.getChildAt(i), depth + 1);
            }
        }
    }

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

            View activityDecor = activity.getWindow() != null ? activity.getWindow().peekDecorView() : null;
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
                    applyToHierarchy(root, sharedHost, config, true, false, false, false, 0, force);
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
            boolean insideGlassSurface,
            boolean clearOpaquePageFills,
            boolean glassListRows,
            int depth,
            boolean force
    ) {
        if (view == null || depth > MAX_TRAVERSAL_DEPTH || isMixerInternal(view)) {
            return;
        }
        if (isMediaOrExcludedView(view)) {
            return;
        }

        boolean nextInsideGlass = insideGlassSurface;

        if (insideGlassSurface) {
            if (isChromeView(view) || isTabOrInnerChrome(view)) {
                clearOpaqueBackground(view);
            } else if (isStandaloneInteractiveControl(view)) {
                LiquidGlassDrawable.Role btnRole = classifyInteractiveControl(view);
                if (btnRole != null) {
                    applyGlassToView(view, host, btnRole, config, force);
                }
            }
        } else {
            LiquidGlassDrawable.Role role = classifyView(view, insideSecondaryWindow, glassListRows);
            if (role != null) {
                applyGlassToView(view, host, role, config, force);
                nextInsideGlass = true;
            } else if (clearOpaquePageFills && !insideSecondaryWindow && isOpaquePageOrListContainer(view)) {
                clearOpaqueBackground(view);
            }
        }

        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            hookDynamicChildrenIfNeeded(vg);
            int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                View child = vg.getChildAt(i);
                if (child == null) continue;
                applyToHierarchy(child, host, config, insideSecondaryWindow, nextInsideGlass,
                        clearOpaquePageFills, glassListRows, depth + 1, force);
            }
        }
    }

    private static void hookDynamicChildrenIfNeeded(ViewGroup vg) {
        if (HOOKED_CONTAINERS.containsKey(vg)) return;
        String name = vg.getClass().getName();
        boolean isDynamicList = (vg instanceof AdapterView)
                || name.contains("RecyclerView")
                || name.contains("ViewPager")
                || name.contains("ChipGroup");
        if (!isDynamicList) return;

        HOOKED_CONTAINERS.put(vg, Boolean.TRUE);
        ViewGroup.OnHierarchyChangeListener existing = readHierarchyChangeListener(vg);
        vg.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
            @Override
            public void onChildViewAdded(View parent, View child) {
                if (existing != null) existing.onChildViewAdded(parent, child);
                try {
                    Activity act = activeActivityRef.get();
                    if (act != null && !act.isFinishing() && !act.isDestroyed()
                            && LiquidDroidPrefs.isEnabled(act)) {
                        ActivityGlassState state = ACTIVITY_STATES.get(act);
                        if (state != null) {
                            LiquidGlassDrawable.Config cfg = buildConfig(act, state.qualityController);
                            boolean clearPage = LiquidDroidPrefs.getBackdrop(act) != LiquidDroidPrefs.Backdrop.LIVE;
                            boolean listRows = LiquidDroidPrefs.isGlassListRowsEnabled(act);
                            applyToHierarchy(child, state.backdropHost, cfg, false, false, clearPage, listRows, 0, false);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onChildViewRemoved(View parent, View child) {
                if (existing != null) existing.onChildViewRemoved(parent, child);
            }
        });
    }

    private static void clearOpaqueBackground(View view) {
        try {
            Drawable bg = view.getBackground();
            if (bg == null || bg instanceof LiquidGlassDrawable) return;
            if (!isSolidOpaqueFill(bg, view.getBackgroundTintList())) return;

            SavedViewState saved = SAVED_VIEWS.get(view);
            if (saved == null) {
                saved = new SavedViewState(
                        bg,
                        view.getBackgroundTintList(),
                        view.getPaddingLeft(),
                        view.getPaddingTop(),
                        view.getPaddingRight(),
                        view.getPaddingBottom());
                SAVED_VIEWS.put(view, saved);
            }
            view.setBackgroundTintList(null);
            view.setBackgroundColor(Color.TRANSPARENT);
            view.setPadding(saved.padL, saved.padT, saved.padR, saved.padB);
        } catch (Throwable ignored) {
        }
    }

    private static void applyGlassToView(
            View view,
            LiquidBackdropHost host,
            LiquidGlassDrawable.Role role,
            LiquidGlassDrawable.Config config,
            boolean force
    ) {
        try {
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
                        view.getPaddingBottom());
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

            view.setBackgroundTintList(null);
            view.setBackground(glass);
            view.setPadding(saved.padL, saved.padT, saved.padR, saved.padB);
        } catch (Throwable ignored) {
        }
    }

    private static void restoreHierarchy(View view, int depth) {
        if (view == null || depth > MAX_TRAVERSAL_DEPTH || isMixerInternal(view)) return;
        SavedViewState saved = SAVED_VIEWS.remove(view);
        if (saved != null) {
            try {
                view.setBackground(saved.originalBackground);
                view.setBackgroundTintList(saved.originalTintList);
                view.setPadding(saved.padL, saved.padT, saved.padR, saved.padB);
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

    private static LiquidGlassDrawable.Role classifyView(
            View view,
            boolean insideSecondaryWindow,
            boolean glassListRows
    ) {
        if (view.getVisibility() != View.VISIBLE) return null;
        String className = view.getClass().getName();
        String simple = view.getClass().getSimpleName();

        if (isTabOrInnerChrome(view)) return null;

        if (insideSecondaryWindow) {
            if (hasOpaqueOrRoundedBackground(view) || className.contains("AlertDialogLayout")
                    || className.contains("BottomSheet") || className.contains("PopupBackgroundView")
                    || className.contains("MenuPopup") || simple.contains("DropDown")) {
                return LiquidGlassDrawable.Role.DIALOG_SHEET;
            }
        }

        if (isChromeView(view)) return LiquidGlassDrawable.Role.CHROME_BAR;

        LiquidGlassDrawable.Role controlRole = classifyInteractiveControl(view);
        if (controlRole != null) return controlRole;

        if (className.contains("CardView") || className.contains("BottomSheet")
                || className.contains("Snackbar") || simple.contains("Sheet")) {
            return LiquidGlassDrawable.Role.PANEL_CARD;
        }

        if (glassListRows) {
            ViewParent parent = view.getParent();
            if (parent != null) {
                String parentName = parent.getClass().getName();
                if ((parent instanceof AdapterView || parentName.contains("RecyclerView"))
                        && view instanceof ViewGroup) {
                    return LiquidGlassDrawable.Role.PANEL_CARD;
                }
            }
        }

        return null;
    }

    private static boolean isStandaloneInteractiveControl(View view) {
        String className = view.getClass().getName();
        return className.contains("FloatingActionButton")
                || className.contains("Chip")
                || view instanceof EditText
                || view instanceof SearchView
                || className.contains("SearchBar");
    }

    private static LiquidGlassDrawable.Role classifyInteractiveControl(View view) {
        String className = view.getClass().getName();
        if (className.contains("FloatingActionButton") || className.contains("ExtendedFloatingActionButton")) {
            return LiquidGlassDrawable.Role.TINTED_CTA;
        }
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
        }
        return null;
    }

    private static boolean isChromeView(View view) {
        String name = view.getClass().getName();
        return name.contains("AppBarLayout")
                || name.contains("Toolbar")
                || name.contains("ActionBarContainer")
                || name.contains("BottomNavigationView")
                || name.contains("NavigationBarView")
                || name.contains("NavigationRailView")
                || name.contains("NavigationView")
                || name.contains("TabLayout")
                || name.contains("BottomAppBar");
    }

    private static boolean isTabOrInnerChrome(View view) {
        String name = view.getClass().getName();
        return name.contains("TabView")
                || name.contains("SlidingTabIndicator")
                || name.contains("ActionMenuView")
                || name.contains("NavigationBarItemView")
                || name.contains("CollapsingToolbarLayout");
    }

    private static boolean isOpaquePageOrListContainer(View view) {
        if (!(view instanceof ViewGroup)) return false;
        String name = view.getClass().getName();
        return (view instanceof FrameLayout && view.getId() == android.R.id.content)
                || (view instanceof ScrollView)
                || (view instanceof HorizontalScrollView)
                || (view instanceof AdapterView)
                || name.contains("RecyclerView")
                || name.contains("CoordinatorLayout")
                || name.contains("DrawerLayout")
                || name.contains("SwipeRefreshLayout")
                || name.contains("ViewPager")
                || name.contains("NestedScrollView")
                || name.contains("ConstraintLayout")
                || name.equals("android.widget.LinearLayout")
                || name.equals("android.widget.FrameLayout")
                || name.equals("android.widget.RelativeLayout");
    }

    private static boolean isSolidOpaqueFill(Drawable bg, ColorStateList tint) {
        if (bg instanceof ColorDrawable) {
            return Color.alpha(((ColorDrawable) bg).getColor()) > 180;
        }
        if (bg.getClass().getName().contains("MaterialShapeDrawable")) {
            int c = extractBrandColor(bg, tint);
            return c != 0 && Color.alpha(c) > 180;
        }
        return false;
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

    private static boolean isMixerInternal(View view) {
        return LiquidMixerOverlay.MIXER_TAG.equals(view.getTag());
    }

    private static boolean hasVisibleBackground(View view) {
        Drawable bg = view.getBackground();
        if (bg == null) return false;
        if (bg instanceof ColorDrawable) return Color.alpha(((ColorDrawable) bg).getColor()) > 18;
        return bg.getOpacity() != android.graphics.PixelFormat.TRANSPARENT || view.getBackgroundTintList() != null;
    }

    private static boolean hasOpaqueOrRoundedBackground(View view) {
        Drawable bg = view.getBackground();
        if (bg == null) return false;
        if (bg instanceof LiquidGlassDrawable) return true;
        if (bg instanceof ColorDrawable) return Color.alpha(((ColorDrawable) bg).getColor()) > 90;
        if (bg instanceof GradientDrawable || bg instanceof RippleDrawable) return true;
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
                if (res instanceof Float && (Float) res > 0f) return (Float) res;
            } catch (Throwable ignored) {
            }
        }
        if (view.getClass().getName().contains("CardView")) {
            try {
                Method m = view.getClass().getMethod("getRadius");
                Object res = m.invoke(view);
                if (res instanceof Float && (Float) res > 0f) return (Float) res;
            } catch (Throwable ignored) {
            }
            return 18f * density;
        }
        return 0f;
    }

    private static int extractBrandColor(Drawable drawable, ColorStateList tintList) {
        if (tintList != null) {
            int c = tintList.getDefaultColor();
            if (Color.alpha(c) > 60) return c;
        }
        Drawable unwrapped = unwrapDrawable(drawable);
        if (unwrapped instanceof ColorDrawable) return ((ColorDrawable) unwrapped).getColor();
        if (unwrapped instanceof GradientDrawable && Build.VERSION.SDK_INT >= 24) {
            ColorStateList csl = ((GradientDrawable) unwrapped).getColor();
            if (csl != null) return csl.getDefaultColor();
        }
        if (unwrapped != null && unwrapped.getClass().getName().contains("MaterialShapeDrawable")) {
            try {
                Method m = unwrapped.getClass().getMethod("getFillColor");
                Object res = m.invoke(unwrapped);
                if (res instanceof ColorStateList) return ((ColorStateList) res).getDefaultColor();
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
            if (d instanceof DrawableWrapper) d = ((DrawableWrapper) d).getDrawable();
            else if (d instanceof RippleDrawable && ((RippleDrawable) d).getNumberOfLayers() > 0) d = ((RippleDrawable) d).getDrawable(0);
            else if (d instanceof LayerDrawable && ((LayerDrawable) d).getNumberOfLayers() > 0) d = ((LayerDrawable) d).getDrawable(0);
            else if (d instanceof StateListDrawable) d = d.getCurrent();
            else break;
        }
        return d;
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

        SavedViewState(Drawable bg, ColorStateList tint, int l, int t, int r, int b) {
            this.originalBackground = bg;
            this.originalTintList = tint;
            this.padL = l;
            this.padT = t;
            this.padR = r;
            this.padB = b;
        }
    }
}
