package app.liquiddroid.morphe.extension;

import android.graphics.BitmapShader;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.os.Build;

/**
 * Direct AGSL (Android 13+ / API 33+) port of LiquidDroid's optical lens shader
 * (library/glass/src/lens.wgsl).
 *
 * Executes directly on a Canvas Paint via Paint.setShader(RuntimeShader) with an optional
 * screen-aligned PixelCopy BitmapShader bound as `uniform shader source` — completely avoiding
 * RenderNode/RenderEffect display-list cycles.
 */
final class LiquidLensShader {

    static final float TAG_REGULAR = 0.0f;
    static final float TAG_CONTROL_THIN = 0.38f;
    static final float TAG_CLEAR = 1.0f;
    static final float TAG_REGULAR_SMALL = -1.0f;
    static final float TAG_REGULAR_MEDIUM = -2.0f;
    static final float TAG_CLEAR_LARGE = -3.0f;
    static final float TAG_REGULAR_LARGE = -4.0f;

    private static final String SHARED_OPTICS =
            "float sdContinuous(float2 p, float2 halfSize, float radius) {\n"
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
            + "float rolloff(float dist, float height) {\n"
            + "    float v = 1.0 - clamp(dist / max(0.0001, height), 0.0, 1.0);\n"
            + "    return (v * v) / (1.0 + sqrt(max(0.0, 1.0 - v * v)));\n"
            + "}\n"
            + "\n"
            + "float edgeGloss(float depth, float vertical, float pixel) {\n"
            + "    if (depth >= 8.0) return 0.0;\n"
            + "    float fall = clamp(0.5 + (1.0 - depth) / max(pixel, 0.001), 0.0, 1.0);\n"
            + "    float direct = (depth < 1.0) ? (fall * (1.0 - 0.75 * max(0.0, depth))) : 0.0;\n"
            + "    float key = direct * clamp((vertical - 0.173648) / 0.826352, 0.0, 1.0);\n"
            + "    float diffuse = clamp((vertical - 0.615661) / 0.384339, 0.0, 1.0) * clamp(1.0 - depth * 0.125, 0.0, 1.0);\n"
            + "    return min(1.0, key + diffuse / (1.0 + 11.333333 * (1.0 - diffuse)));\n"
            + "}\n";

    /**
     * Full refracting LiquidDroid lens.wgsl AGSL shader sampling the live window BitmapShader.
     */
    private static final String REFRACT_LENS_AGSL =
            "uniform shader source;\n"
            + "uniform float2 size;\n"
            + "uniform float2 viewOrigin;\n"
            + "uniform float2 windowSize;\n"
            + "uniform float corner;\n"
            + "uniform float density;\n"
            + "uniform float opacity;\n"
            + "uniform float veil;\n"
            + "uniform float isDark;\n"
            + "uniform float recipeTag;\n"
            + "uniform float wideScatter;\n"
            + "uniform float refractScale;\n"
            + "uniform float4 tintRgba;\n"
            + "uniform float4 contact;\n"
            + "\n"
            + SHARED_OPTICS
            + "\n"
            + "half4 main(float2 fragCoord) {\n"
            + "    float invD = 1.0 / max(density, 1.0);\n"
            + "    float2 halfSize = max(size * 0.5 * invD, float2(1.0));\n"
            + "    float2 local = (fragCoord - size * 0.5) * invD;\n"
            + "    float halfShort = min(halfSize.x, halfSize.y);\n"
            + "    float radius = clamp(corner, 0.0, halfShort);\n"
            + "\n"
            + "    bool useContinuous = (recipeTag <= -3.0) || (radius * 1.528 < halfShort && radius > 0.5);\n"
            + "    float dist = useContinuous ? sdContinuous(local, halfSize, radius) : sdRounded(local, halfSize, radius);\n"
            + "    float edgeDistance = -dist;\n"
            + "\n"
            + "    float2 normal;\n"
            + "    if (useContinuous) {\n"
            + "        float eps = 0.5;\n"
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
            + "    float pixel = max(abs(normal.x) + abs(normal.y), 0.0001) * invD;\n"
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
            + "    float2 inwardPx = normal * (peak * sag * (1.0 + front * 0.17) * density);\n"
            + "    float2 lo = float2(0.5);\n"
            + "    float2 hi = max(lo, windowSize - float2(0.5));\n"
            + "    float2 samplePos = clamp(fragCoord + viewOrigin - inwardPx, lo, hi);\n"
            + "    half4 bg = source.eval(samplePos);\n"
            + "    float3 rgb = float3(bg.rgb);\n"
            + "\n"
            + "    if (wideScatter > 0.5 && clear > 0.95 && halfShort > 28.0) {\n"
            + "        float2 tap = float2(4.1, 1.9) * density;\n"
            + "        float2 diag = float2(tap.y, -tap.x);\n"
            + "        float3 wide = 0.25 * (\n"
            + "            float3(source.eval(clamp(samplePos + tap, lo, hi)).rgb) +\n"
            + "            float3(source.eval(clamp(samplePos - tap, lo, hi)).rgb) +\n"
            + "            float3(source.eval(clamp(samplePos + diag, lo, hi)).rgb) +\n"
            + "            float3(source.eval(clamp(samplePos - diag, lo, hi)).rgb)\n"
            + "        );\n"
            + "        rgb = mix(rgb, wide, 0.27);\n"
            + "    }\n"
            + "\n"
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
            + "        float densityLoss = isDark * y * (0.54 - 0.20 * small);\n"
            + "        float scatter = (1.0 - isDark) * (0.285 - 0.13 * small) * (1.0 - y);\n"
            + "        lift += (1.0 - veil) * mix(densityLoss + scatter, 0.025 * (1.0 - y), clear) * (1.0 - 0.38 * polish);\n"
            + "        c = mix(float3(y) + chroma * mix(1.20 + 0.10 * isDark, 1.06, clear), milk, clamp(lift, 0.0, 0.94));\n"
            + "    } else {\n"
            + "        bool compact = (recipeTag < -0.5 && recipeTag > -1.5) || (recipeTag >= 0.0 && halfShort <= 64.0);\n"
            + "        float reduction = y * (compact ? 0.40 : 0.65);\n"
            + "        float gain = 1.0 - reduction;\n"
            + "        float slope = mix(mix(0.504, gain, isDark), 0.955, clear);\n"
            + "        float black = 0.125 + 0.395 * (1.0 - isDark) * (1.0 - clear);\n"
            + "        float saturation = mix(mix(0.96, gain * (1.3 + 0.39 * reduction), isDark), 1.06, clear);\n"
            + "        c = float3(black + y * slope) + saturation * chroma;\n"
            + "        if (recipeTag < -3.5) {\n"
            + "            float vertical = abs(normal.y);\n"
            + "            float shoulder = mix(0.015, 0.050 * isDark, vertical);\n"
            + "            float light = 0.030 - 0.032 * y;\n"
            + "            c += float3(mix(light, -0.009, isDark) - shoulder * t2) - chroma * (0.032 * (1.0 - isDark));\n"
            + "        }\n"
            + "    }\n"
            + "\n"
            + "    float reflection = edgeGloss(edgeDistance, abs(normal.y), pixel) * (tinted ? 0.52 : 1.0);\n"
            + "    float3 exposed = c * mix(0.912, 1.267, clear) + float3(mix(0.147, 0.20, clear));\n"
            + "    c = mix(c, exposed, reflection);\n"
            + "\n"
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
            + "    c = clamp(c, 0.0, 1.0);\n"
            + "    return half4(half3(c * alpha), half(alpha));\n"
            + "}\n";

    /**
     * Pure translucent LiquidDroid optical chrome AGSL shader (no backdrop texture needed).
     * Used before the first PixelCopy frame arrives, on FLAG_SECURE windows, or in Frosted mode.
     */
    private static final String TRANSLUCENT_LENS_AGSL =
            "uniform float2 size;\n"
            + "uniform float corner;\n"
            + "uniform float density;\n"
            + "uniform float opacity;\n"
            + "uniform float veil;\n"
            + "uniform float isDark;\n"
            + "uniform float recipeTag;\n"
            + "uniform float4 tintRgba;\n"
            + "uniform float4 contact;\n"
            + "\n"
            + SHARED_OPTICS
            + "\n"
            + "half4 main(float2 fragCoord) {\n"
            + "    float invD = 1.0 / max(density, 1.0);\n"
            + "    float2 halfSize = max(size * 0.5 * invD, float2(1.0));\n"
            + "    float2 local = (fragCoord - size * 0.5) * invD;\n"
            + "    float halfShort = min(halfSize.x, halfSize.y);\n"
            + "    float radius = clamp(corner, 0.0, halfShort);\n"
            + "\n"
            + "    bool useContinuous = (recipeTag <= -3.0) || (radius * 1.528 < halfShort && radius > 0.5);\n"
            + "    float dist = useContinuous ? sdContinuous(local, halfSize, radius) : sdRounded(local, halfSize, radius);\n"
            + "    float edgeDistance = -dist;\n"
            + "\n"
            + "    float2 q = abs(local) - halfSize + float2(radius);\n"
            + "    float2 outward = max(q, float2(0.0));\n"
            + "    float len = length(outward);\n"
            + "    float2 axial = (q.x >= q.y) ? float2(1.0, 0.0) : float2(0.0, 1.0);\n"
            + "    float2 normal = sign(local) * ((len > 0.0001) ? (outward / len) : axial);\n"
            + "\n"
            + "    float pixel = max(abs(normal.x) + abs(normal.y), 0.0001) * invD;\n"
            + "    float mask = clamp(0.5 + edgeDistance / max(pixel, 0.001), 0.0, 1.0);\n"
            + "    if (mask <= 0.001) {\n"
            + "        return half4(0.0);\n"
            + "    }\n"
            + "\n"
            + "    bool tinted = tintRgba.a > 0.01;\n"
            + "    float3 milk = tinted ? tintRgba.rgb : mix(float3(1.0), float3(0.11, 0.11, 0.12), isDark);\n"
            + "    float baseAlpha = tinted ? clamp(tintRgba.a, 0.55, 0.85) : clamp(max(veil, 0.36), 0.18, 0.86);\n"
            + "    float reflection = edgeGloss(edgeDistance, abs(normal.y), pixel) * (tinted ? 0.52 : 1.0);\n"
            + "\n"
            + "    float spot = 0.0;\n"
            + "    if (contact.z > 0.001) {\n"
            + "        float2 delta = contact.xy - local;\n"
            + "        float reach = max(0.5, min(1.5 * halfShort, 80.0) * (1.0 + 3.0 * contact.w));\n"
            + "        float d2 = dot(delta, delta) / (reach * reach);\n"
            + "        spot = contact.z * exp2(-0.564 * d2) * (1.0 - smoothstep(3.5, 5.0, d2));\n"
            + "    }\n"
            + "\n"
            + "    float invV = clamp(1.0 - fragCoord.y / max(size.y, 1.0), 0.0, 1.0);\n"
            + "    float sheen = (invV * invV * invV) * (isDark > 0.5 ? 0.10 : 0.22);\n"
            + "    float3 c = clamp(milk + float3(reflection * 0.42 + sheen + spot * 0.28), 0.0, 1.0);\n"
            + "    float outA = mask * opacity * clamp(baseAlpha + reflection * 0.35 + spot * 0.20, 0.0, 1.0);\n"
            + "    return half4(half3(c * outA), half(outA));\n"
            + "}\n";

    private static volatile boolean refractFailed = false;
    private static volatile boolean translucentFailed = false;

    private Object refractShaderObj;     // RuntimeShader on API 33+
    private Object translucentShaderObj; // RuntimeShader on API 33+

    static boolean isSupported() {
        return Build.VERSION.SDK_INT >= 33 && !(refractFailed && translucentFailed);
    }

    boolean bindToPaint(
            Paint paint,
            BitmapShader backdropShader,
            float widthPx,
            float heightPx,
            float originX,
            float originY,
            float windowW,
            float windowH,
            float cornerDp,
            float density,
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
        if (Build.VERSION.SDK_INT < 33) {
            return false;
        }
        try {
            if (backdropShader != null && windowW > 1f && windowH > 1f && !refractFailed) {
                RuntimeShader rs = getOrCreateRefract();
                if (rs != null) {
                    rs.setInputShader("source", backdropShader);
                    rs.setFloatUniform("size", widthPx, heightPx);
                    rs.setFloatUniform("viewOrigin", originX, originY);
                    rs.setFloatUniform("windowSize", windowW, windowH);
                    rs.setFloatUniform("corner", cornerDp);
                    rs.setFloatUniform("density", Math.max(1f, density));
                    rs.setFloatUniform("opacity", Math.max(0f, Math.min(1f, opacity)));
                    rs.setFloatUniform("veil", Math.max(0f, Math.min(0.95f, veil)));
                    rs.setFloatUniform("isDark", isDark ? 1.0f : 0.0f);
                    rs.setFloatUniform("recipeTag", recipeTag);
                    rs.setFloatUniform("wideScatter", wideScatter ? 1.0f : 0.0f);
                    rs.setFloatUniform("refractScale", refractionEnabled ? 1.0f : 0.0f);
                    setTintAndContact(rs, tintArgb, contactLocalDpX, contactLocalDpY, contactIntensity, contactDissipation);
                    paint.setShader(rs);
                    return true;
                }
            }

            if (!translucentFailed) {
                RuntimeShader rs = getOrCreateTranslucent();
                if (rs != null) {
                    rs.setFloatUniform("size", widthPx, heightPx);
                    rs.setFloatUniform("corner", cornerDp);
                    rs.setFloatUniform("density", Math.max(1f, density));
                    rs.setFloatUniform("opacity", Math.max(0f, Math.min(1f, opacity)));
                    rs.setFloatUniform("veil", Math.max(0f, Math.min(0.95f, veil)));
                    rs.setFloatUniform("isDark", isDark ? 1.0f : 0.0f);
                    rs.setFloatUniform("recipeTag", recipeTag);
                    setTintAndContact(rs, tintArgb, contactLocalDpX, contactLocalDpY, contactIntensity, contactDissipation);
                    paint.setShader(rs);
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private RuntimeShader getOrCreateRefract() {
        if (Build.VERSION.SDK_INT < 33 || refractFailed) return null;
        if (refractShaderObj == null) {
            try {
                refractShaderObj = new RuntimeShader(REFRACT_LENS_AGSL);
            } catch (Throwable t) {
                refractFailed = true;
                return null;
            }
        }
        return (RuntimeShader) refractShaderObj;
    }

    private RuntimeShader getOrCreateTranslucent() {
        if (Build.VERSION.SDK_INT < 33 || translucentFailed) return null;
        if (translucentShaderObj == null) {
            try {
                translucentShaderObj = new RuntimeShader(TRANSLUCENT_LENS_AGSL);
            } catch (Throwable t) {
                translucentFailed = true;
                return null;
            }
        }
        return (RuntimeShader) translucentShaderObj;
    }

    private static void setTintAndContact(
            RuntimeShader rs,
            int tintArgb,
            float contactLocalDpX,
            float contactLocalDpY,
            float contactIntensity,
            float contactDissipation
    ) {
        if (Build.VERSION.SDK_INT < 33) return;
        if (tintArgb != 0) {
            rs.setFloatUniform(
                    "tintRgba",
                    Color.red(tintArgb) / 255f,
                    Color.green(tintArgb) / 255f,
                    Color.blue(tintArgb) / 255f,
                    Color.alpha(tintArgb) / 255f);
        } else {
            rs.setFloatUniform("tintRgba", 0f, 0f, 0f, 0f);
        }
        rs.setFloatUniform(
                "contact",
                contactLocalDpX,
                contactLocalDpY,
                Math.max(0f, Math.min(1f, contactIntensity)),
                Math.max(0f, Math.min(1f, contactDissipation)));
    }

    /**
     * Evaluates LiquidDroid's Gaussian-CDF tail polynomial (lens.wgsl).
     */
    static float tail(float value) {
        float d = Math.max(-2f, Math.min(2f, value));
        float d2 = d * d;
        float poly = 0.560546f - d2 * (0.168213f - d2 * (0.0344543f - 0.00295448f * d2));
        return Math.max(0f, Math.min(1f, 0.5f - d * poly));
    }
}
