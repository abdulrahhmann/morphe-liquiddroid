package app.liquiddroid.morphe.extension;

import android.graphics.Color;
import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;

/**
 * Hardware-accelerated AGSL (Android 13+ / API 33+) port of LiquidDroid's optical shader
 * (library/glass/src/lens.wgsl and library/portable/src/main/kotlin/dev/liquiddroid/portable/RuneBackdrop.kt).
 *
 * Implements:
 * - Continuous rounded-corner SDF (squircle curve for large panes, circular capsule for compact pills)
 * - Circular sag optical rolloff: v^2 / (1 + sqrt(1 - v^2))
 * - Calibrated LiquidDroid bevel & inward reach (Clear: 18dp / 32.5dp; Regular/Large: 20dp / 60dp capped at halfShort)
 * - Optional 4-tap wide bilinear halo for Full-quality Clear glass
 * - Display-space luminance compression & Rec. 709 chroma saturation grading per material recipe
 * - Feathered 1dp key edge_gloss + diffuse shoulder reflection
 * - Spring-driven Gaussian contact light (spot + directional refractive wave front + color dodge)
 */
final class LiquidLensShader {

    /**
     * Optical material recipe tags matching LiquidDroid's material.rs optical_tag / lens.wgsl.
     */
    static final float TAG_REGULAR = 0.0f;
    static final float TAG_CONTROL_THIN = 0.38f;
    static final float TAG_CLEAR = 1.0f;
    static final float TAG_REGULAR_SMALL = -1.0f;
    static final float TAG_REGULAR_MEDIUM = -2.0f;
    static final float TAG_CLEAR_LARGE = -3.0f;
    static final float TAG_REGULAR_LARGE = -4.0f;

    /**
     * Authentic AGSL port of LiquidDroid's lens.wgsl optical glass shader.
     * Evaluated on a pre-blurred RenderNode sample via RenderEffect.createRuntimeShaderEffect(shader, "source").
     */
    private static final String LIQUID_DROID_LENS_AGSL =
            "uniform shader source;\n"
            + "uniform float2 extent;\n"        // half size in sample-grid pixels
            + "uniform float2 sampleSize;\n"    // total sampleNode dimensions in sample-grid pixels
            + "uniform float pad;\n"            // padding around pane in sample-grid pixels
            + "uniform float corner;\n"         // corner radius in logical dp
            + "uniform float dpPerGrid;\n"      // logical dp per sample-grid pixel (step / density)
            + "uniform float opacity;\n"        // overall optical opacity (0..1)
            + "uniform float veil;\n"           // recipe tint veil (0.025 Clear, 0.20-0.34 Regular, 0.72-0.79 Panel)
            + "uniform float isDark;\n"         // 0.0 light, 1.0 dark
            + "uniform float recipeTag;\n"      // LiquidDroid material tag (-4..1)
            + "uniform float wideScatter;\n"    // 1.0 to enable 4-tap wide halo on Full-quality Clear panes
            + "uniform float refractScale;\n"   // 1.0 for optical refraction, 0.0 for frosted-only
            + "uniform float4 tintRgba;\n"      // optional CTA/brand tint (a > 0.01 activates LiquidDroid tinted mode)
            + "uniform float4 contact;\n"       // contact.xy in local dp, contact.z intensity, contact.w dissipation
            + "\n"
            // Continuous rounded-corner SDF (smooth curvature transition matching LiquidDroid/Rune).
            + "float sdContinuous(float2 p, float2 halfSize, float radius) {\n"
            + "    float2 q = abs(p) - halfSize + float2(radius);\n"
            + "    float2 qPos = max(q, float2(0.0));\n"
            + "    float2 q2 = qPos * qPos;\n"
            + "    float v = dot(q2, q2);\n"
            + "    float outer = v > 0.0 ? pow(v, 0.25) : 0.0;\n"
            + "    return outer + min(max(q.x, q.y), 0.0) - radius;\n"
            + "}\n"
            + "\n"
            + "float sdRounded(float2 p, float2 halfSize, float radius) {\n"
            + "    float2 q = abs(p) - halfSize + float2(radius);\n"
            + "    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - radius;\n"
            + "}\n"
            + "\n"
            // Circular sag rolloff from lens.wgsl: preserves subtle curvature near the flat interior.
            + "float rolloff(float dist, float height) {\n"
            + "    float v = 1.0 - clamp(dist / max(0.0001, height), 0.0, 1.0);\n"
            + "    return (v * v) / (1.0 + sqrt(max(0.0, 1.0 - v * v)));\n"
            + "}\n"
            + "\n"
            // Feathered 1dp key specular rim + diffuse shoulder reflection from lens.wgsl.
            + "float edgeGloss(float depth, float vertical, float pixel) {\n"
            + "    if (depth >= 8.0) return 0.0;\n"
            + "    float fall = clamp(0.5 + (1.0 - depth) / max(pixel, 0.001), 0.0, 1.0);\n"
            + "    float direct = (depth < 1.0) ? (fall * (1.0 - 0.75 * max(0.0, depth))) : 0.0;\n"
            + "    float key = direct * clamp((vertical - 0.173648) / 0.826352, 0.0, 1.0);\n"
            + "    float diffuse = clamp((vertical - 0.615661) / 0.384339, 0.0, 1.0) * clamp(1.0 - depth * 0.125, 0.0, 1.0);\n"
            + "    return min(1.0, key + diffuse / (1.0 + 11.333333 * (1.0 - diffuse)));\n"
            + "}\n"
            + "\n"
            + "half4 main(float2 fragCoord) {\n"
            + "    float2 localGrid = fragCoord - float2(pad) - extent;\n"
            + "    float2 halfSize = max(extent * dpPerGrid, float2(1.0));\n"
            + "    float2 local = localGrid * dpPerGrid;\n"
            + "    float halfShort = min(halfSize.x, halfSize.y);\n"
            + "    float radius = clamp(corner, 0.0, halfShort);\n"
            + "\n"
            + "    bool useContinuous = (recipeTag <= -3.0) || (radius * 1.528 < halfShort && radius > 0.5);\n"
            + "    float dist = useContinuous ? sdContinuous(local, halfSize, radius) : sdRounded(local, halfSize, radius);\n"
            + "    float edgeDistance = -dist;\n"
            + "\n"
            + "    // Analytical / central-difference surface normal.\n"
            + "    float2 normal;\n"
            + "    if (useContinuous) {\n"
            + "        float eps = max(0.35, dpPerGrid * 0.5);\n"
            + "        float gx = sdContinuous(local + float2(eps, 0.0), halfSize, radius)\n"
            + "                 - sdContinuous(local - float2(eps, 0.0), halfSize, radius);\n"
            + "        float gy = sdContinuous(local + float2(0.0, eps), halfSize, radius)\n"
            + "                 - sdContinuous(local - float2(0.0, eps), halfSize, radius);\n"
            + "        float gLen = length(float2(gx, gy));\n"
            + "        normal = gLen > 0.0001 ? float2(gx, gy) / gLen : float2(0.0, -1.0);\n"
            + "    } else {\n"
            + "        float2 q = abs(local) - halfSize + float2(radius);\n"
            + "        float2 outward = max(q, float2(0.0));\n"
            + "        float len = length(outward);\n"
            + "        float2 axial = (q.x >= q.y) ? float2(1.0, 0.0) : float2(0.0, 1.0);\n"
            + "        normal = sign(local) * ((len > 0.0001) ? (outward / len) : axial);\n"
            + "    }\n"
            + "\n"
            + "    float pixel = max(abs(normal.x) + abs(normal.y), 0.0001) * dpPerGrid;\n"
            + "    float alpha = clamp(0.5 + edgeDistance / max(pixel, 0.001), 0.0, 1.0) * opacity;\n"
            + "    if (alpha <= 0.001) {\n"
            + "        return half4(0.0);\n"
            + "    }\n"
            + "\n"
            + "    bool deepClear = (recipeTag < -2.5 && recipeTag > -3.5);\n"
            + "    float clear = deepClear ? 1.0 : max(0.0, recipeTag);\n"
            + "    bool shallow = (clear > 0.95) && !deepClear;\n"
            + "    bool tinted = tintRgba.a > 0.01;\n"
            + "    float small = 1.0 - smoothstep(24.0, 65.0, halfShort);\n"
            + "\n"
            + "    float bevel = shallow ? 18.0 : min(0.5 * halfShort, 20.0);\n"
            + "    float t = 1.0 - clamp(edgeDistance / max(bevel, 0.5), 0.0, 1.0);\n"
            + "    float t2 = t * t;\n"
            + "    float sag = rolloff(edgeDistance, bevel);\n"
            + "    float peak = (shallow ? 32.5 : min(60.0, halfShort)) * refractScale;\n"
            + "\n"
            + "    // Contact lighting envelope from lens.wgsl.\n"
            + "    float spot = 0.0;\n"
            + "    float front = 0.0;\n"
            + "    if (contact.z > 0.001) {\n"
            + "        float2 delta = contact.xy - local;\n"
            + "        float reach = max(0.5, min(1.5 * halfShort, 80.0) * (1.0 + 3.0 * contact.w));\n"
            + "        float d2 = dot(delta, delta) / (reach * reach);\n"
            + "        float weight = exp2(-0.564 * d2) * (1.0 - smoothstep(3.5, 5.0, d2));\n"
            + "        spot = contact.z * weight;\n"
            + "        front = spot * clamp(0.5 - dot(normal, delta) / reach, 0.0, 1.0);\n"
            + "    }\n"
            + "\n"
            + "    float2 inwardGrid = normal * (peak * sag * (1.0 + front * 0.17) / max(dpPerGrid, 0.001));\n"
            + "    float2 lo = float2(0.5);\n"
            + "    float2 hi = max(lo, sampleSize - float2(0.5));\n"
            + "    float2 uv = clamp(fragCoord - inwardGrid, lo, hi);\n"
            + "    half4 bg = source.eval(uv);\n"
            + "    float3 rgb = float3(bg.rgb);\n"
            + "    float bgA = float(bg.a);\n"
            + "    if (bgA > 0.001 && bgA < 0.999) {\n"
            + "        rgb = clamp(rgb / bgA, 0.0, 1.0);\n"
            + "    }\n"
            + "\n"
            + "    // Full-quality Clear 4-tap wide bilinear halo from lens.wgsl.\n"
            + "    if (wideScatter > 0.5 && clear > 0.95 && halfShort > 28.0) {\n"
            + "        float2 tap = float2(4.1, 1.9) / max(dpPerGrid, 0.001);\n"
            + "        float2 diag = float2(tap.y, -tap.x);\n"
            + "        float3 wide = 0.25 * (\n"
            + "            float3(source.eval(clamp(uv + tap, lo, hi)).rgb) +\n"
            + "            float3(source.eval(clamp(uv - tap, lo, hi)).rgb) +\n"
            + "            float3(source.eval(clamp(uv + diag, lo, hi)).rgb) +\n"
            + "            float3(source.eval(clamp(uv - diag, lo, hi)).rgb)\n"
            + "        );\n"
            + "        rgb = mix(rgb, wide, 0.27);\n"
            + "    }\n"
            + "\n"
            + "    float opaque = smoothstep(0.92, 1.0, bgA);\n"
            + "    float y = dot(rgb, float3(0.2126, 0.7152, 0.0722));\n"
            + "    float polish = t2 * (3.0 - 2.0 * t);\n"
            + "    float3 chroma = rgb - float3(y);\n"
            + "    float3 milk = mix(float3(1.0), float3(0.092, 0.096, 0.115), isDark);\n"
            + "    float lift = veil;\n"
            + "    float3 c;\n"
            + "\n"
            + "    if (tinted) {\n"
            + "        milk = tintRgba.rgb;\n"
            + "        lift = clamp(tintRgba.a, 0.55, 0.88);\n"
            + "        c = mix(rgb * 0.64 + milk * (0.36 * y), milk, lift);\n"
            + "    } else if (veil > 0.65) {\n"
            + "        // Panel recipe: higher fill density for readable dialogs, sheets, and forms.\n"
            + "        float densityLoss = isDark * y * (0.54 - 0.20 * small);\n"
            + "        float scatter = (1.0 - isDark) * (0.285 - 0.13 * small) * (1.0 - y);\n"
            + "        lift += (1.0 - veil) * mix(densityLoss + scatter, 0.025 * (1.0 - y), clear) * (1.0 - 0.38 * polish);\n"
            + "        c = mix(float3(y) + chroma * mix(1.20 + 0.10 * isDark, 1.06, clear), milk, clamp(lift, 0.0, 0.94));\n"
            + "    } else {\n"
            + "        // Regular & Clear display-space luminance compression + chroma saturation grading.\n"
            + "        bool compact = (recipeTag < -0.5 && recipeTag > -1.5) || (recipeTag >= 0.0 && halfShort <= 64.0);\n"
            + "        float reduction = y * (compact ? 0.40 : 0.65);\n"
            + "        float gain = 1.0 - reduction;\n"
            + "        float slope = mix(mix(0.504, gain, isDark), 0.955, clear);\n"
            + "        float black = 0.125 + 0.395 * (1.0 - isDark) * (1.0 - clear);\n"
            + "        float saturation = mix(mix(0.96, gain * (1.3 + 0.39 * reduction), isDark), 1.06, clear);\n"
            + "        c = float3(black + y * slope) + saturation * chroma;\n"
            + "        if (recipeTag < -3.5) {\n"
            + "            // RegularLarge wide-face scatter shoulder from lens.wgsl.\n"
            + "            float vertical = abs(normal.y);\n"
            + "            float shoulder = mix(0.015, 0.050 * isDark, vertical);\n"
            + "            float light = 0.030 - 0.032 * y;\n"
            + "            c += float3(mix(light, -0.009, isDark) - shoulder * t2) - chroma * (0.032 * (1.0 - isDark));\n"
            + "        }\n"
            + "        lift = mix(mix(0.52, 0.46, isDark), 0.125, clear);\n"
            + "        milk = mix(milk, float3(1.0), clear);\n"
            + "    }\n"
            + "\n"
            + "    // Narrow specular lobe + diffuse return brightening the transmitted color.\n"
            + "    float reflection = edgeGloss(edgeDistance, abs(normal.y), pixel) * (tinted ? 0.52 : 1.0);\n"
            + "    float3 exposed = c * mix(0.912, 1.267, clear) + float3(mix(0.147, 0.20, clear));\n"
            + "    c = mix(c, exposed, reflection);\n"
            + "\n"
            + "    // Touch contact light & directional color dodge.\n"
            + "    float lit = clamp(spot * (tinted ? 0.085 : 0.14) + front * (0.29 * t2 * t2 + 0.23 * reflection), 0.0, 1.0);\n"
            + "    if (lit > 0.0) {\n"
            + "        float cY = dot(c, float3(0.2126, 0.7152, 0.0722));\n"
            + "        float3 sat = c - float3(cY);\n"
            + "        float height = mix(0.40, 0.75, isDark);\n"
            + "        float cGain = 1.0 / max(0.05, 1.0 - mix(height, 0.70, clear));\n"
            + "        float3 dodge = clamp((c + 0.5 * sat) * cGain, 0.0, 1.2);\n"
            + "        c = mix(c, dodge, lit) + 0.035 * spot * (sat + float3(0.5));\n"
            + "    }\n"
            + "\n"
            + "    float glint = max(lit, reflection);\n"
            + "    float backing = max(lift, glint);\n"
            + "    c = mix(mix(milk, float3(1.0), glint), c, opaque);\n"
            + "    c = clamp(c, 0.0, 1.0);\n"
            + "    float coverage = alpha * mix(backing, 1.0, opaque);\n"
            + "    return half4(half3(c * coverage), half(coverage));\n"
            + "}\n";

    private static volatile boolean shaderCompileFailed = false;

    private final RuntimeShader runtimeShader;

    private LiquidLensShader(RuntimeShader runtimeShader) {
        this.runtimeShader = runtimeShader;
    }

    static LiquidLensShader create() {
        if (Build.VERSION.SDK_INT < 33 || shaderCompileFailed) {
            return null;
        }
        try {
            return new LiquidLensShader(new RuntimeShader(LIQUID_DROID_LENS_AGSL));
        } catch (Throwable t) {
            shaderCompileFailed = true;
            return null;
        }
    }

    /**
     * Builds the RenderEffect chain (pre-blur -> LiquidDroid optical lens AGSL shader)
     * matching RuneBackdrop.kt's RenderEffect.createChainEffect(lens, frost).
     */
    RenderEffect buildRenderEffect(
            float extentGridW,
            float extentGridH,
            float sampleGridW,
            float sampleGridH,
            float padGrid,
            float cornerDp,
            float dpPerGrid,
            float blurGridPx,
            float opacity,
            float veil,
            boolean isDark,
            float recipeTag,
            boolean wideScatter,
            boolean refractionEnabled,
            int tintArgb,
            float contactLocalDpX,
            float contactLocalDpY,
            float contactIntensity,
            float contactDissipation
    ) {
        if (Build.VERSION.SDK_INT < 33 || runtimeShader == null) {
            return null;
        }
        try {
            runtimeShader.setFloatUniform("extent", extentGridW * 0.5f, extentGridH * 0.5f);
            runtimeShader.setFloatUniform("sampleSize", sampleGridW, sampleGridH);
            runtimeShader.setFloatUniform("pad", padGrid);
            runtimeShader.setFloatUniform("corner", cornerDp);
            runtimeShader.setFloatUniform("dpPerGrid", Math.max(0.05f, dpPerGrid));
            runtimeShader.setFloatUniform("opacity", Math.max(0f, Math.min(1f, opacity)));
            runtimeShader.setFloatUniform("veil", Math.max(0f, Math.min(0.95f, veil)));
            runtimeShader.setFloatUniform("isDark", isDark ? 1.0f : 0.0f);
            runtimeShader.setFloatUniform("recipeTag", recipeTag);
            runtimeShader.setFloatUniform("wideScatter", wideScatter ? 1.0f : 0.0f);
            runtimeShader.setFloatUniform("refractScale", refractionEnabled ? 1.0f : 0.0f);

            if (tintArgb != 0) {
                runtimeShader.setFloatUniform(
                        "tintRgba",
                        Color.red(tintArgb) / 255f,
                        Color.green(tintArgb) / 255f,
                        Color.blue(tintArgb) / 255f,
                        Color.alpha(tintArgb) / 255f);
            } else {
                runtimeShader.setFloatUniform("tintRgba", 0f, 0f, 0f, 0f);
            }

            runtimeShader.setFloatUniform(
                    "contact",
                    contactLocalDpX,
                    contactLocalDpY,
                    Math.max(0f, Math.min(1f, contactIntensity)),
                    Math.max(0f, Math.min(1f, contactDissipation)));

            RenderEffect lens = RenderEffect.createRuntimeShaderEffect(runtimeShader, "source");
            if (blurGridPx > 0.25f) {
                RenderEffect frost = RenderEffect.createBlurEffect(
                        blurGridPx, blurGridPx, Shader.TileMode.CLAMP);
                return RenderEffect.createChainEffect(lens, frost);
            }
            return lens;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Evaluates LiquidDroid's Gaussian-CDF tail polynomial (lens.wgsl) on CPU for soft shadows.
     */
    static float tail(float value) {
        float d = Math.max(-2f, Math.min(2f, value));
        float d2 = d * d;
        float poly = 0.560546f - d2 * (0.168213f - d2 * (0.0344543f - 0.00295448f * d2));
        return Math.max(0f, Math.min(1f, 0.5f - d * poly));
    }
}
