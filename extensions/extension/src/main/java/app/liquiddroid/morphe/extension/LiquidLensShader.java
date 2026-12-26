package app.liquiddroid.morphe.extension;

import android.graphics.BitmapShader;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.os.Build;

/**
 * True iOS 26 Liquid Glass AGSL shader (Android 13+ / API 33+), combining LiquidDroid's
 * continuous-corner SDF & circular-sag optical rolloff (lens.wgsl) with authentic iOS 26
 * crystal glass aesthetics:
 *
 * - Strong curved-bevel Snell refraction (26-38 dp rim bend) + subtle 1.04x droplet lensing
 * - Prismatic RGB chromatic aberration along curved glass lips
 * - Crystal-clear smoked/ice glass body (high vibrancy, zero chalky grey washout)
 * - Signature iOS 26 bright dual-sided Fresnel specular catchlights (top-left primary +
 *   bottom-right counter-reflection) + luminous 8dp inner bevel thickness halo
 * - Glossy top meniscus + studio specular sheen so glass gleams even over AMOLED black
 * - Spring-driven interactive touch bloom & refractive wave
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
            + "    // Thick iOS 26 curved lens bevel & strong optical Snell rim bend.\n"
            + "    float bevel = clamp(halfShort * 0.48, 12.0, 22.0);\n"
            + "    float t = 1.0 - clamp(edgeDistance / max(bevel, 1.0), 0.0, 1.0);\n"
            + "    float t2 = t * t;\n"
            + "    float sag = rolloff(edgeDistance, bevel);\n"
            + "    float peak = clamp(halfShort * 0.78, 18.0, 42.0) * refractScale;\n"
            + "\n"
            + "    // Spring contact light.\n"
            + "    float spot = 0.0;\n"
            + "    float front = 0.0;\n"
            + "    if (contact.z > 0.001) {\n"
            + "        float2 delta = contact.xy - local;\n"
            + "        float reach = max(0.5, min(1.5 * halfShort, 80.0) * (1.0 + 3.0 * contact.w));\n"
            + "        float cd2 = dot(delta, delta) / (reach * reach);\n"
            + "        float weight = exp2(-0.564 * cd2) * (1.0 - smoothstep(3.5, 5.0, cd2));\n"
            + "        spot = contact.z * weight;\n"
            + "        front = spot * clamp(0.5 - dot(normal, delta) / reach, 0.0, 1.0);\n"
            + "    }\n"
            + "\n"
            + "    // Curved-bevel refraction + subtle 1.04x center droplet magnification + prismatic RGB dispersion.\n"
            + "    float2 normLocal = local / max(halfSize, float2(1.0));\n"
            + "    float2 magShift = normLocal * (3.5 * refractScale * density);\n"
            + "    float2 inwardPx = normal * (peak * sag * (1.0 + front * 0.22) * density) + magShift;\n"
            + "    float2 lo = float2(0.5);\n"
            + "    float2 hi = max(lo, windowSize - float2(0.5));\n"
            + "    float2 basePos = fragCoord + viewOrigin - inwardPx;\n"
            + "\n"
            + "    float dispPx = (refractScale > 0.05 ? 3.6 : 0.0) * sag * density;\n"
            + "    float2 dispOff = normal * dispPx;\n"
            + "    half4 sR = source.eval(clamp(basePos + dispOff, lo, hi));\n"
            + "    half4 sG = source.eval(clamp(basePos, lo, hi));\n"
            + "    half4 sB = source.eval(clamp(basePos - dispOff, lo, hi));\n"
            + "    float3 rgb = float3(sR.r, sG.g, sB.b);\n"
            + "\n"
            + "    // Rich Rec. 709 crystal vibrancy (keeps real colors glowing cleanly through glass).\n"
            + "    float y = dot(rgb, float3(0.2126, 0.7152, 0.0722));\n"
            + "    float3 vivid = clamp(mix(float3(y), rgb, 1.38), 0.0, 1.0);\n"
            + "    float3 bodyTint = mix(float3(0.98, 0.99, 1.0), float3(0.06, 0.07, 0.095), isDark);\n"
            + "    float bodyMix = mix(clamp(veil, 0.06, 0.68), clamp(veil * 0.42, 0.03, 0.24), clear);\n"
            + "\n"
            + "    float3 c;\n"
            + "    if (tinted) {\n"
            + "        // Vibrant jewel-like Tinted Liquid Glass (e.g., Install button, FAB).\n"
            + "        float lift = clamp(tintRgba.a, 0.48, 0.78);\n"
            + "        c = mix(vivid * 0.55 + tintRgba.rgb * 0.45, tintRgba.rgb, lift);\n"
            + "    } else if (isDark > 0.5) {\n"
            + "        c = mix(vivid * mix(0.76, 0.92, clear), bodyTint, bodyMix);\n"
            + "    } else {\n"
            + "        c = mix(mix(vivid, float3(1.0), mix(0.14, 0.03, clear)), bodyTint, bodyMix);\n"
            + "    }\n"
            + "\n"
            + "    // iOS 26 glossy studio reflection + convex top meniscus + subtle inner bevel thickness.\n"
            + "    float vPos = clamp(fragCoord.y / max(size.y, 1.0), 0.0, 1.0);\n"
            + "    float invV = 1.0 - vPos;\n"
            + "    float topMeniscus = (invV * invV * invV) * mix(0.24, 0.13, isDark);\n"
            + "    float bottomBounce = (vPos * vPos * vPos) * mix(0.09, 0.06, isDark);\n"
            + "    float innerThickness = (t2 * t) * mix(0.18, 0.14, isDark);\n"
            + "    c = clamp(c + float3(topMeniscus + bottomBounce + innerThickness * 0.45), 0.0, 1.0);\n"
            + "\n"
            + "    // Iconic iOS 26 dual-sided bright Fresnel specular rim catchlights.\n"
            + "    float3 n3 = normalize(float3(normal * sag, max(1.0 - sag * 0.88, 0.12)));\n"
            + "    float om = clamp(1.0 - clamp(n3.z, 0.0, 1.0), 0.0, 1.0);\n"
            + "    float om2 = om * om;\n"
            + "    float fresnel = 0.04 + 0.96 * (om2 * om2 * om);\n"
            + "\n"
            + "    float2 lightDir = float2(-0.54, -0.84);\n"
            + "    float d1 = max(0.0, dot(normal, lightDir));\n"
            + "    float d2 = max(0.0, dot(normal, -lightDir));\n"
            + "    float primaryDir = d1 * d1;\n"
            + "    float secondaryDir = (d2 * d2) * 0.62;\n"
            + "\n"
            + "    float outerRim = 1.0 - smoothstep(0.0, 1.35, edgeDistance);\n"
            + "    float innerBand = (1.0 - smoothstep(1.0, 6.5, edgeDistance)) * (0.14 + 0.55 * primaryDir + 0.30 * secondaryDir);\n"
            + "    float specularRim = outerRim * (0.12 + 0.88 * primaryDir + 0.58 * secondaryDir)\n"
            + "            + innerBand * 0.24\n"
            + "            + fresnel * (0.08 + 0.36 * primaryDir + 0.20 * secondaryDir);\n"
            + "    specularRim *= (tinted ? 0.85 : 1.0);\n"
            + "\n"
            + "    // Subtle prismatic cyan/warm edge glint on the brightest glass corners.\n"
            + "    float3 rimTint = mix(float3(1.0), float3(0.84 + 0.18 * normal.x, 0.97, 1.0 - 0.14 * normal.y),\n"
            + "            clamp(outerRim * (primaryDir + secondaryDir) * 0.55, 0.0, 0.55));\n"
            + "    c = clamp(c + rimTint * specularRim * mix(0.95, 0.85, isDark), 0.0, 1.0);\n"
            + "\n"
            + "    if (spot > 0.001) {\n"
            + "        float lit = clamp(spot * 0.24 + front * (0.28 * t2 + 0.30 * outerRim), 0.0, 0.72);\n"
            + "        c = clamp(c + float3(lit), 0.0, 1.0);\n"
            + "    }\n"
            + "\n"
            + "    float outAlpha = mask * clamp(opacity + specularRim * 0.65, 0.0, 1.0);\n"
            + "    return half4(half3(c * outAlpha), half(outAlpha));\n"
            + "}\n";

    /**
     * Pure translucent iOS 26 crystal glass lens (used when backdrop blur is provided natively
     * by SurfaceFlinger BackgroundBlurDrawable or before first PixelCopy completes).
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
            + "    float3 milk = tinted ? tintRgba.rgb : mix(float3(0.98, 0.99, 1.0), float3(0.09, 0.10, 0.13), isDark);\n"
            + "    float baseAlpha = tinted ? clamp(tintRgba.a, 0.52, 0.80) : clamp(veil, 0.18, 0.64);\n"
            + "\n"
            + "    float2 lightDir = float2(-0.54, -0.84);\n"
            + "    float d1 = max(0.0, dot(normal, lightDir));\n"
            + "    float d2 = max(0.0, dot(normal, -lightDir));\n"
            + "    float primaryDir = d1 * d1;\n"
            + "    float secondaryDir = (d2 * d2) * 0.62;\n"
            + "\n"
            + "    float outerRim = 1.0 - smoothstep(0.0, 1.35, edgeDistance);\n"
            + "    float innerBand = (1.0 - smoothstep(1.0, 7.0, edgeDistance)) * (0.14 + 0.50 * primaryDir + 0.28 * secondaryDir);\n"
            + "    float specularRim = outerRim * (0.14 + 0.86 * primaryDir + 0.56 * secondaryDir) + innerBand * 0.25;\n"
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
            + "    float sheen = (invV * invV * invV) * (isDark > 0.5 ? 0.14 : 0.24);\n"
            + "    float3 c = clamp(milk + float3(specularRim * 0.90 + sheen + spot * 0.24), 0.0, 1.0);\n"
            + "    float outA = mask * opacity * clamp(baseAlpha + specularRim * 0.62 + spot * 0.20, 0.0, 1.0);\n"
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
