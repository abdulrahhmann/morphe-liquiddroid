package app.liquiddroid.morphe.extension;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

/**
 * In-app LiquidDroid Glass Mixer and draggable floating trigger pill.
 * Allows live adjustment of LiquidDroid's Material Recipe, Appearance, Quality,
 * Refraction, Adaptive Color, Diffusion, Contact Light, Haptics, and Show FPS.
 */
final class LiquidMixerOverlay {

    static final String MIXER_TAG = "liquiddroid_mixer_overlay_internal";

    private LiquidMixerOverlay() {
    }

    static View createFloatingPill(
            Activity activity,
            LiquidBackdropHost backdropHost,
            LiquidGlassDrawable.Config config,
            Runnable onOpenMixer
    ) {
        float density = activity.getResources().getDisplayMetrics().density;
        TextView pill = new TextView(activity);
        pill.setTag(MIXER_TAG);
        pill.setText("LD");
        pill.setGravity(Gravity.CENTER);
        pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        pill.setTypeface(Typeface.DEFAULT_BOLD);
        pill.setTextColor(config.dark ? 0xFFFAFBFF : 0xFF0A0A0C);
        pill.setAlpha(0.82f);

        int size = Math.round(34 * density);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size);
        lp.gravity = Gravity.BOTTOM | Gravity.END;
        lp.rightMargin = Math.round(12 * density);
        lp.bottomMargin = Math.round(92 * density);
        pill.setLayoutParams(lp);
        pill.setElevation(8 * density);

        LiquidGlassDrawable glass = new LiquidGlassDrawable(
                pill,
                backdropHost,
                LiquidGlassDrawable.Role.CONTROL_PILL,
                size * 0.5f,
                0,
                config);
        pill.setBackground(glass);

        final float touchSlop = 10f * density;
        final float[] dragState = new float[5]; // downRawX, downRawY, startTransX, startTransY, moved
        pill.setOnTouchListener((v, event) -> {
            glass.onTouch(v, event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    dragState[0] = event.getRawX();
                    dragState[1] = event.getRawY();
                    dragState[2] = v.getTranslationX();
                    dragState[3] = v.getTranslationY();
                    dragState[4] = 0f;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - dragState[0];
                    float dy = event.getRawY() - dragState[1];
                    if (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop) {
                        dragState[4] = 1f;
                    }
                    if (dragState[4] > 0.5f) {
                        v.setTranslationX(dragState[2] + dx);
                        v.setTranslationY(dragState[3] + dy);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (dragState[4] < 0.5f && onOpenMixer != null) {
                        onOpenMixer.run();
                    }
                    return true;
                default:
                    return false;
            }
        });

        return pill;
    }

    static void showMixerDialog(
            Activity activity,
            LiquidBackdropHost backdropHost,
            AdaptiveQualityController qualityController,
            Runnable onConfigChanged
    ) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        try {
            boolean dark = LiquidDroidPrefs.isDarkMode(activity);
            float density = activity.getResources().getDisplayMetrics().density;
            int ink = dark ? 0xFFFAFBFF : 0xFF0A0A0C;
            int muted = dark ? 0xFFD6D6DE : 0xFF56565E;

            Dialog dialog = new Dialog(activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

            LinearLayout root = new LinearLayout(activity);
            root.setTag(MIXER_TAG);
            root.setOrientation(LinearLayout.VERTICAL);
            int pad = Math.round(18 * density);
            root.setPadding(pad, pad, pad, pad);

            LiquidGlassDrawable.Config panelCfg = LiquidDroidManager.buildConfig(activity, qualityController);
            LiquidGlassDrawable panelGlass = new LiquidGlassDrawable(
                    root,
                    backdropHost,
                    LiquidGlassDrawable.Role.DIALOG_SHEET,
                    26f * density,
                    0,
                    panelCfg);

            // Header row
            LinearLayout header = new LinearLayout(activity);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout titleCol = new LinearLayout(activity);
            titleCol.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            titleCol.setLayoutParams(titleLp);

            TextView title = new TextView(activity);
            title.setText("LiquidDroid Mixer");
            title.setTextColor(ink);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            titleCol.addView(title);

            TextView subtitle = new TextView(activity);
            AdaptiveQualityController.Tier activeTier = qualityController != null
                    ? qualityController.effectiveTier(LiquidDroidPrefs.getQualityMode(activity))
                    : AdaptiveQualityController.Tier.FULL;
            subtitle.setText("API " + Build.VERSION.SDK_INT + " · Active tier: " + activeTier.name());
            subtitle.setTextColor(muted);
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            titleCol.addView(subtitle);
            header.addView(titleCol);

            Switch masterSwitch = new Switch(activity);
            masterSwitch.setChecked(LiquidDroidPrefs.isEnabled(activity));
            masterSwitch.setOnCheckedChangeListener((btn, checked) -> {
                LiquidDroidPrefs.setEnabled(activity, checked);
                onConfigChanged.run();
            });
            header.addView(masterSwitch);
            root.addView(header);

            addSpacer(activity, root, 12);

            // Backdrop selector (Live App + Wallpaper + LiquidDroid gallery shaders)
            addSectionLabel(activity, root, "Backdrop", muted);
            LiquidDroidPrefs.Backdrop[] backdrops = LiquidDroidPrefs.Backdrop.values();
            String[] backdropLabels = new String[backdrops.length];
            int currentBackdropIdx = 0;
            LiquidDroidPrefs.Backdrop currentBackdrop = LiquidDroidPrefs.getBackdrop(activity);
            for (int i = 0; i < backdrops.length; i++) {
                if (backdrops[i] == LiquidDroidPrefs.Backdrop.LIVE) backdropLabels[i] = "Live";
                else if (backdrops[i] == LiquidDroidPrefs.Backdrop.WALLPAPER) backdropLabels[i] = "Wall";
                else backdropLabels[i] = backdrops[i].label;
                if (backdrops[i] == currentBackdrop) currentBackdropIdx = i;
            }
            addChipRow(activity, root, backdropLabels, currentBackdropIdx, dark, ink, idx -> {
                LiquidDroidPrefs.setBackdrop(activity, backdrops[idx]);
                onConfigChanged.run();
            });

            addSpacer(activity, root, 10);

            // Material Recipe selector
            addSectionLabel(activity, root, "Material Recipe", muted);
            LiquidDroidPrefs.Recipe[] recipes = LiquidDroidPrefs.Recipe.values();
            String[] recipeLabels = new String[recipes.length];
            int currentRecipeIdx = 0;
            LiquidDroidPrefs.Recipe currentRecipe = LiquidDroidPrefs.getRecipe(activity);
            for (int i = 0; i < recipes.length; i++) {
                recipeLabels[i] = recipes[i].label;
                if (recipes[i] == currentRecipe) currentRecipeIdx = i;
            }
            addChipRow(activity, root, recipeLabels, currentRecipeIdx, dark, ink, idx -> {
                LiquidDroidPrefs.setRecipe(activity, recipes[idx]);
                onConfigChanged.run();
            });

            addSpacer(activity, root, 10);

            // Appearance selector
            addSectionLabel(activity, root, "Appearance", muted);
            LiquidDroidPrefs.Appearance[] appearances = LiquidDroidPrefs.Appearance.values();
            String[] appearanceLabels = new String[appearances.length];
            int currentAppIdx = 0;
            LiquidDroidPrefs.Appearance currentApp = LiquidDroidPrefs.getAppearance(activity);
            for (int i = 0; i < appearances.length; i++) {
                appearanceLabels[i] = appearances[i].label;
                if (appearances[i] == currentApp) currentAppIdx = i;
            }
            addChipRow(activity, root, appearanceLabels, currentAppIdx, dark, ink, idx -> {
                LiquidDroidPrefs.setAppearance(activity, appearances[idx]);
                onConfigChanged.run();
            });

            addSpacer(activity, root, 10);

            // Quality selector
            addSectionLabel(activity, root, "Quality", muted);
            LiquidDroidPrefs.QualityMode[] qualities = LiquidDroidPrefs.QualityMode.values();
            String[] qualityLabels = new String[qualities.length];
            int currentQualIdx = 0;
            LiquidDroidPrefs.QualityMode currentQual = LiquidDroidPrefs.getQualityMode(activity);
            for (int i = 0; i < qualities.length; i++) {
                qualityLabels[i] = qualities[i] == LiquidDroidPrefs.QualityMode.AUTOMATIC ? "Auto" : qualities[i].label;
                if (qualities[i] == currentQual) currentQualIdx = i;
            }
            addChipRow(activity, root, qualityLabels, currentQualIdx, dark, ink, idx -> {
                LiquidDroidPrefs.setQualityMode(activity, qualities[idx]);
                onConfigChanged.run();
            });

            addSpacer(activity, root, 12);

            // Diffusion slider
            int diffPct = Math.round(LiquidDroidPrefs.getDiffusion(activity) * 100f);
            TextView diffLabel = addSectionLabel(activity, root, "Diffusion · " + diffPct + "%", muted);
            SeekBar diffBar = new SeekBar(activity);
            diffBar.setMax(100);
            diffBar.setProgress(diffPct);
            diffBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    diffLabel.setText("Diffusion · " + progress + "%");
                    if (fromUser) {
                        LiquidDroidPrefs.setDiffusion(activity, progress / 100f);
                        onConfigChanged.run();
                    }
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                }
            });
            root.addView(diffBar);

            addSpacer(activity, root, 8);

            // Toggle switches
            addSwitchRow(activity, root, "Optical Refraction (AGSL Lens)", ink,
                    LiquidDroidPrefs.isRefractionEnabled(activity), checked -> {
                        LiquidDroidPrefs.setRefractionEnabled(activity, checked);
                        onConfigChanged.run();
                    });

            addSwitchRow(activity, root, "Adaptive Brand Tint", ink,
                    LiquidDroidPrefs.isAdaptiveColorEnabled(activity), checked -> {
                        LiquidDroidPrefs.setAdaptiveColorEnabled(activity, checked);
                        onConfigChanged.run();
                    });

            addSwitchRow(activity, root, "Spring Contact Lighting", ink,
                    LiquidDroidPrefs.isContactLightEnabled(activity), checked -> {
                        LiquidDroidPrefs.setContactLightEnabled(activity, checked);
                        onConfigChanged.run();
                    });

            addSwitchRow(activity, root, "Touch Haptics", ink,
                    LiquidDroidPrefs.isHapticsEnabled(activity), checked -> {
                        LiquidDroidPrefs.setHapticsEnabled(activity, checked);
                        onConfigChanged.run();
                    });

            addSwitchRow(activity, root, "Glass List Rows", ink,
                    LiquidDroidPrefs.isGlassListRowsEnabled(activity), checked -> {
                        LiquidDroidPrefs.setGlassListRowsEnabled(activity, checked);
                        onConfigChanged.run();
                    });

            addSwitchRow(activity, root, "Show Floating Pill (or 3-finger tap)", ink,
                    LiquidDroidPrefs.isShowMixerPill(activity), checked -> {
                        LiquidDroidPrefs.setShowMixerPill(activity, checked);
                        onConfigChanged.run();
                    });

            addSwitchRow(activity, root, "Show Live FPS Counter", ink,
                    LiquidDroidPrefs.isShowFps(activity), checked -> {
                        LiquidDroidPrefs.setShowFps(activity, checked);
                        onConfigChanged.run();
                    });

            addSpacer(activity, root, 12);

            // Footer buttons
            LinearLayout footer = new LinearLayout(activity);
            footer.setOrientation(LinearLayout.HORIZONTAL);
            footer.setGravity(Gravity.END);

            TextView resetBtn = makeActionPill(activity, "Reset", dark, muted);
            resetBtn.setOnClickListener(v -> {
                LiquidDroidPrefs.resetDefaults(activity);
                onConfigChanged.run();
                dialog.dismiss();
            });
            footer.addView(resetBtn);

            View gap = new View(activity);
            gap.setLayoutParams(new LinearLayout.LayoutParams(Math.round(8 * density), 1));
            footer.addView(gap);

            TextView doneBtn = makeActionPill(activity, "Done", dark, ink);
            doneBtn.setOnClickListener(v -> dialog.dismiss());
            footer.addView(doneBtn);

            root.addView(footer);

            ScrollView scroller = new ScrollView(activity);
            scroller.setTag(MIXER_TAG);
            scroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
            scroller.addView(root);

            dialog.setContentView(scroller);
            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(panelGlass);
                window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
                WindowManager.LayoutParams lp = window.getAttributes();
                lp.width = Math.min(
                        Math.round(activity.getResources().getDisplayMetrics().widthPixels - 24 * density),
                        Math.round(420 * density));
                lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
                lp.y = Math.round(18 * density);
                lp.dimAmount = 0.22f;
                if (Build.VERSION.SDK_INT >= 31) {
                    try {
                        int blurPx = Math.round((20f + LiquidDroidPrefs.getDiffusion(activity) * 32f) * density);
                        window.setBackgroundBlurRadius(blurPx);
                    } catch (Throwable ignored) {
                    }
                }
                window.setAttributes(lp);
            }
            dialog.show();
        } catch (Throwable ignored) {
        }
    }

    private interface IntConsumer {
        void accept(int index);
    }

    private interface BoolConsumer {
        void accept(boolean value);
    }

    private static TextView addSectionLabel(Activity activity, LinearLayout parent, String text, int color) {
        float density = activity.getResources().getDisplayMetrics().density;
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Math.round(6 * density);
        tv.setLayoutParams(lp);
        parent.addView(tv);
        return tv;
    }

    private static void addChipRow(
            Activity activity,
            LinearLayout parent,
            String[] labels,
            int selectedIdx,
            boolean dark,
            int ink,
            IntConsumer onSelect
    ) {
        float density = activity.getResources().getDisplayMetrics().density;
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView[] chips = new TextView[labels.length];

        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            TextView chip = new TextView(activity);
            chip.setText(labels[i]);
            chip.setGravity(Gravity.CENTER);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            chip.setTypeface(Typeface.DEFAULT_BOLD);
            int padH = Math.round(8 * density);
            int padV = Math.round(7 * density);
            chip.setPadding(padH, padV, padH, padV);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = Math.round(5 * density);
            chip.setLayoutParams(lp);

            styleChip(chip, i == selectedIdx, dark, ink, density);
            chip.setOnClickListener(v -> {
                for (int j = 0; j < chips.length; j++) {
                    styleChip(chips[j], j == index, dark, ink, density);
                }
                onSelect.accept(index);
            });
            chips[i] = chip;
            row.addView(chip);
        }
        parent.addView(row);
    }

    private static void styleChip(TextView chip, boolean selected, boolean dark, int ink, float density) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(14 * density);
        if (selected) {
            bg.setColor(dark ? Color.argb(95, 255, 255, 255) : Color.argb(215, 10, 10, 12));
            bg.setStroke(Math.max(1, Math.round(1f * density)),
                    dark ? Color.argb(170, 255, 255, 255) : Color.argb(190, 10, 10, 12));
            chip.setTextColor(dark ? 0xFFFFFFFF : 0xFFFFFFFF);
        } else {
            bg.setColor(dark ? Color.argb(30, 255, 255, 255) : Color.argb(26, 10, 10, 12));
            bg.setStroke(Math.max(1, Math.round(0.75f * density)),
                    dark ? Color.argb(55, 255, 255, 255) : Color.argb(45, 10, 10, 12));
            chip.setTextColor(ink);
        }
        chip.setBackground(bg);
    }

    private static void addSwitchRow(
            Activity activity,
            LinearLayout parent,
            String label,
            int ink,
            boolean initial,
            BoolConsumer onChange
    ) {
        float density = activity.getResources().getDisplayMetrics().density;
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Math.round(4 * density), 0, Math.round(4 * density));

        TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextColor(ink);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tv);

        Switch sw = new Switch(activity);
        sw.setChecked(initial);
        sw.setOnCheckedChangeListener((b, checked) -> onChange.accept(checked));
        row.addView(sw);

        parent.addView(row);
    }

    private static TextView makeActionPill(Activity activity, String label, boolean dark, int textColor) {
        float density = activity.getResources().getDisplayMetrics().density;
        TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(Math.round(16 * density), Math.round(8 * density),
                Math.round(16 * density), Math.round(8 * density));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(16 * density);
        bg.setColor(dark ? Color.argb(42, 255, 255, 255) : Color.argb(28, 10, 10, 12));
        bg.setStroke(Math.max(1, Math.round(0.8f * density)),
                dark ? Color.argb(90, 255, 255, 255) : Color.argb(60, 10, 10, 12));
        tv.setBackground(bg);
        return tv;
    }

    private static void addSpacer(Activity activity, LinearLayout parent, int dp) {
        float density = activity.getResources().getDisplayMetrics().density;
        View spacer = new View(activity);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(1, Math.round(dp * density)));
        parent.addView(spacer);
    }
}
