package app.liquiddroid.morphe.extension;

import android.graphics.BitmapShader;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.os.Build;

/**
 * Direct AGSL (Android 13+ / API 33+) optical Liquid Glass shader ported from
 * LiquidDroid (lens.wgsl) and calibrated cleanly in sRGB display space:
 *
 * - Continuous squircle SDF corners for large panes, smooth circular capsules for pills
 * - Circular-sag optical rolloff (v^2 / (1 + sqrt(1 - v^2))) bending the ambient backdrop at curved bevels
 * - Subtle prismatic RGB chromatic dispersion along curved glass lips
 * - Deep, high-contrast obsidian dark glass & luminous crystal light glass (zero milky grey washout)
 * - Dual-sided directional Schlick Fresnel specular catchlights (top-left primary + bottom-right return)
 * - Spring-driven Gaussian contact light + directional refractive wave front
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
            + "}\n";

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
            + "        float eps = 0.45;\n"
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
            + "    float mask = clamp(0.5 + edgeDistance / max(pixel, 0.001), 0.0, 1.0);\n"
            + "    if (mask <= 0.001) {\n"
            + "        return half4(0.0);\n"
            + "    }\n"
            + "\n"
            + "    bool deepClear = (recipeTag < -2.5 && recipeTag > -3.5);\n"
            + "    float clear = deepClear ? 1.0 : max(0.0, recipeTag);\n"
            + "    bool tinted = tintRgba.a > 0.01;\n"
            + "\n"
            + "    float bevel = clamp(halfShort * 0.42, 10.0, 20.0);\n"
            + "    float t = 1.0 - clamp(edgeDistance / max(bevel, 1.0), 0.0, 1.0);\n"
            + "    float t2 = t * t;\n"
            + "    float sag = rolloff(edgeDistance, bevel);\n"
            + "    float peak = clamp(halfShort * 0.65, 14.0, 36.0) * refractScale;\n"
            + "\n"
            + "    // Spring-driven contact light envelope from lens.wgsl.\n"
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
            + "    // Curved-bevel refraction + subtle prismatic chromatic dispersion on the glass lip.\n"
            + "    float2 inwardPx = normal * (peak * sag * (1.0 + front * 0.20) * density);\n"
            + "    float2 lo = float2(0.5);\n"
            + "    float2 hi = max(lo, windowSize - float2(0.5));\n"
            + "    float2 basePos = fragCoord + viewOrigin - inwardPx;\n"
            + "    float dispPx = (refractScale > 0.05 ? 2.6 : 0.0) * sag * density;\n"
            + "    float2 dispOff = normal * dispPx;\n"
            + "    half4 sR = source.eval(clamp(basePos + dispOff, lo, hi));\n"
            + "    half4 sG = source.eval(clamp(basePos, lo, hi));\n"
            + "    half4 sB = source.eval(clamp(basePos - dispOff, lo, hi));\n"
            + "    float3 rgb = float3(sR.r, sG.g, sB.b);\n"
            + "\n"
            + "    if (wideScatter > 0.5 && clear > 0.95 && halfShort > 24.0) {\n"
            + "        float2 tap = float2(4.0, 1.8) * density;\n"
            + "        float2 diag = float2(tap.y, -tap.x);\n"
            + "        float3 wide = 0.25 * (\n"
            + "            float3(source.eval(clamp(basePos + tap, lo, hi)).rgb) +\n"
            + "            float3(source.eval(clamp(basePos - tap, lo, hi)).rgb) +\n"
            + "            float3(source.eval(clamp(basePos + diag, lo, hi)).rgb) +\n"
            + "            float3(source.eval(clamp(basePos - diag, lo, hi)).rgb)\n"
            + "        );\n"
            + "        rgb = mix(rgb, wide, 0.24);\n"
            + "    }\n"
            + "\n"
            + "    // Rich Rec. 709 optical vibrancy boost + calibrated sRGB obsidian/crystal glass body.\n"
            + "    float y = dot(rgb, float3(0.2126, 0.7152, 0.0722));\n"
            + "    float3 vivid = clamp(mix(float3(y), rgb, mix(1.32, 1.46, isDark)), 0.0, 1.0);\n"
            + "    float3 bodyTint = mix(float3(0.97, 0.985, 1.0), float3(0.048, 0.056, 0.078), isDark);\n"
            + "    float bodyMix = mix(clamp(veil, 0.06, 0.84), clamp(veil * 0.52, 0.04, 0.35), clear);\n"
            + "\n"
            + "    float3 c;\n"
            + "    if (tinted) {\n"
            + "        float lift = clamp(tintRgba.a, 0.55, 0.84);\n"
            + "        c = mix(vivid * 0.58 + tintRgba.rgb * 0.42, tintRgba.rgb, lift);\n"
            + "    } else if (isDark > 0.5) {\n"
            + "        // Deep obsidian dark glass: keep dark backdrop rich and crisp for white text.\n"
            + "        float3 compressed = vivid * mix(0.62, 0.84, clear);\n"
            + "        c = mix(compressed, bodyTint, bodyMix);\n"
            + "    } else {\n"
            + "        // Luminous crystal light glass: airy white frost with lively refracted color.\n"
            + "        float3 lifted = mix(vivid, float3(1.0), mix(0.18, 0.04, clear));\n"
            + "        c = mix(lifted, bodyTint, bodyMix);\n"
            + "    }\n"
            + "\n"
            + "    // Sculpted 3D top meniscus sheen + subtle bottom inner depth.\n"
            + "    float vPos = clamp(fragCoord.y / max(size.y, 1.0), 0.0, 1.0);\n"
            + "    float invV = 1.0 - vPos;\n"
            + "    float topMeniscus = (invV * invV * invV) * mix(0.16, 0.075, isDark);\n"
            + "    float bottomBounce = (vPos * vPos * vPos) * mix(0.05, 0.032, isDark);\n"
            + "    float innerDepth = sag * mix(0.03, 0.09, isDark);\n"
            + "    c = clamp(c + float3(topMeniscus + bottomBounce) - float3(innerDepth * 0.45), 0.0, 1.0);\n"
            + "\n"
            + "    // Directional dual-sided Schlick Fresnel specular rim (bright catchlights, invisible sides).\n"
            + "    float3 n3 = normalize(float3(normal * sag, max(1.0 - sag * 0.86, 0.14)));\n"
            + "    float om = clamp(1.0 - clamp(n3.z, 0.0, 1.0), 0.0, 1.0);\n"
            + "    float om2 = om * om;\n"
            + "    float fresnel = 0.04 + 0.96 * (om2 * om2 * om);\n"
            + "\n"
            + "    float2 lightDir = float2(-0.5547, -0.8321);\n"
            + "    float d1 = max(0.0, dot(normal, lightDir));\n"
            + "    float d2 = max(0.0, dot(normal, -lightDir));\n"
            + "    float primaryDir = d1 * d1;\n"
            + "    float secondaryDir = (d2 * d2) * 0.42;\n"
            + "\n"
            + "    float rimLine = 1.0 - smoothstep(0.0, 1.15, edgeDistance);\n"
            + "    float innerGlow = (t2 * t) * 0.20;\n"
            + "    float specularRim = (rimLine * (0.04 + 0.56 * primaryDir + 0.28 * secondaryDir)\n"
            + "            + innerGlow * (0.02 + 0.16 * primaryDir + 0.08 * secondaryDir)\n"
            + "            + fresnel * (0.05 + 0.26 * primaryDir + 0.12 * secondaryDir))\n"
            + "            * (tinted ? 0.65 : mix(1.0, 0.82, isDark));\n"
            + "\n"
            + "    // Subtle iridescent rim tint along brightest bevel catchlights.\n"
            + "    float3 rimTint = mix(float3(1.0), float3(0.86 + 0.14 * normal.x, 0.96, 1.0 - 0.10 * normal.y), clamp(rimLine * (primaryDir + secondaryDir) * 0.45, 0.0, 0.45));\n"
            + "    c = clamp(c + rimTint * specularRim, 0.0, 1.0);\n"
            + "\n"
            + "    // Subtle dark hairline on unlit edge so light glass stays crisp.\n"
            + "    float unlitHairline = (1.0 - smoothstep(0.0, 0.85, edgeDistance)) * (1.0 - primaryDir) * mix(0.08, 0.18, isDark);\n"
            + "    c = clamp(c - float3(unlitHairline), 0.0, 1.0);\n"
            + "\n"
            + "    // Interactive spring contact glow.\n"
            + "    if (spot > 0.001) {\n"
            + "        float lit = clamp(spot * 0.20 + front * (0.24 * t2 + 0.22 * rimLine), 0.0, 0.65);\n"
            + "        c = clamp(c + float3(lit), 0.0, 1.0);\n"
            + "    }\n"
            + "\n"
            + "    float outAlpha = mask * clamp(opacity + specularRim * 0.55, 0.0, 1.0);\n"
            + "    return half4(half3(c * outAlpha), half(outAlpha));\n"
            + "}\n";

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
            + "    float3 milk = tinted ? tintRgba.rgb : mix(float3(0.97, 0.985, 1.0), float3(0.075, 0.082, 0.105), isDark);\n"
            + "    float baseAlpha = tinted ? clamp(tintRgba.a, 0.58, 0.86) : clamp(max(veil, 0.38), 0.24, 0.84);\n"
            + "\n"
            + "    float2 lightDir = float2(-0.5547, -0.8321);\n"
            + "    float d1 = max(0.0, dot(normal, lightDir));\n"
            + "    float d2 = max(0.0, dot(normal, -lightDir));\n"
            + "    float rimLine = 1.0 - smoothstep(0.0, 1.15, edgeDistance);\n"
            + "    float specularRim = rimLine * (0.04 + 0.52 * (d1 * d1) + 0.24 * (d2 * d2)) * mix(0.95, 0.72, isDark);\n"
            + "\n"
            + "    float spot = 0.0;\n"
            + "    if (contact.z > 0.001) {\n"
            + "        float2 delta = contact.xy - local;\n"
            + "        float reach = max(0.5, min(1.5 * halfShort, 80.0) * (1.0 + 3.0 * contact.w));\n"
            + "        float cd2 = dot(delta, delta) / (reach * reach);\n"
            + "        spot = contact.z * exp2(-0.564 * cd2) * (1.0 - smoothstep(3.5, 5.0, cd2));\n"
            + "    }\n"
            + "\n"
            + "    float invV = clamp(1.0 - fragCoord.y / max(size.y, 1.0), 0.0, 1.0);\n"
            + "    float sheen = (invV * invV * invV) * (isDark > 0.5 ? 0.07 : 0.16);\n"
            + "    float3 c = clamp(milk + float3(specularRim + sheen + spot * 0.22), 0.0, 1.0);\n"
            + "    float outA = mask * opacity * clamp(baseAlpha + specularRim * 0.45 + spot * 0.18, 0.0, 1.0);\n"
            + "    return half4(half3(c * outA), half(outA));\n"
            + "}\n";

    private static volatile boolean refractFailed = false;
    private static volatile boolean translucentFailed = false;

    private Object refractShaderObj;
    private Object translucentShaderObj;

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

    static float tail(float value) {
        float d = Math.max(-2f, Math.min(2f, value));
        float d2 = d * d;
        float poly = 0.560546f - d2 * (0.168213f - d2 * (0.0344543f - 0.00295448f * d2));
        return Math.max(0f, Math.min(1f, 0.5f - d * poly));
    }
}
