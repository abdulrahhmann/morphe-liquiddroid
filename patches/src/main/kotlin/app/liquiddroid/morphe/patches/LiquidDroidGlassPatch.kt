package app.liquiddroid.morphe.patches

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.packageMetadata
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.patch.stringOption

private const val INIT_PROVIDER_CLASS = "app.liquiddroid.morphe.extension.LiquidDroidInitProvider"

private const val META_RECIPE = "liquiddroid.default_recipe"
private const val META_QUALITY = "liquiddroid.default_quality"
private const val META_REFRACTION = "liquiddroid.default_refraction"
private const val META_SHOW_MIXER = "liquiddroid.show_mixer_pill"
private const val META_SHOW_FPS = "liquiddroid.show_fps"

@Suppress("unused")
val liquidDroidGlassPatch = patch(
    name = "LiquidDroid Glass",
    description = "Applies LiquidDroid's optical Liquid Glass engine universally across any Android app " +
        "(toolbars, navigation bars, cards, buttons, dialogs, bottom sheets, and popups) with live " +
        "RenderNode backdrop refraction, AGSL lens.wgsl shaders, spring contact lighting, adaptive " +
        "frame-budget quality scaling, and a live in-app Glass Mixer.",
    default = false,
) {
    // Omitting compatibleWith(...) makes this a universal Morphe patch applicable to any APK.
    extendWith("extensions/liquiddroid.mpe")

    val materialRecipe by stringOption(
        key = "materialRecipe",
        default = "Regular",
        values = mapOf(
            "Regular (balanced diffusion & refraction)" to "Regular",
            "Clear (low diffusion, crisp optical edge)" to "Clear",
            "Panel (higher opacity for dense text)" to "Panel",
            "Frosted (blur & sheen, no refraction)" to "Frosted",
        ),
        title = "Default material recipe",
        description = "Initial LiquidDroid glass material applied across surfaces. Can be changed live inside the app via the Glass Mixer.",
    )

    val qualityMode by stringOption(
        key = "qualityMode",
        default = "Automatic",
        values = mapOf(
            "Automatic (adaptive frame-budget scaling)" to "Automatic",
            "Full (optical refraction on all surfaces)" to "Full",
            "Balanced (optical controls, frosted panels)" to "Balanced",
            "Frosted (blur & rim sheen only)" to "Frosted",
        ),
        title = "Default quality mode",
        description = "Initial LiquidDroid quality tier. Automatic monitors Android frame metrics and adapts dynamically.",
    )

    val refractionEnabled by booleanOption(
        key = "refractionEnabled",
        default = true,
        title = "Enable optical refraction",
        description = "Enables LiquidDroid's AGSL lens refraction shader on Android 13+ (and subtle optical magnification on Android 12).",
    )

    val showMixerPill by booleanOption(
        key = "showMixerPill",
        default = true,
        title = "Show floating Glass Mixer button",
        description = "Shows a subtle draggable Liquid Glass pill to tune materials live. You can always triple-finger tap to open the mixer even when hidden.",
    )

    val showFpsCounter by booleanOption(
        key = "showFpsCounter",
        default = false,
        title = "Show live FPS counter",
        description = "Shows LiquidDroid's non-interactive frame-rate and active quality tier readout.",
    )

    execute {
        val selectedRecipe = materialRecipe?.trim().takeUnless { it.isNullOrEmpty() } ?: "Regular"
        val selectedQuality = qualityMode?.trim().takeUnless { it.isNullOrEmpty() } ?: "Automatic"
        val selectedRefraction = refractionEnabled ?: true
        val selectedShowMixer = showMixerPill ?: true
        val selectedShowFps = showFpsCounter ?: false

        resourceXml("AndroidManifest.xml").use { manifest ->
            val application = manifest.elements("application").firstOrNull()
                ?: throw PatchException("AndroidManifest.xml is missing an <application> element.")

            // Register LiquidDroidInitProvider so the universal engine attaches before Application.onCreate().
            val alreadyRegistered = manifest.elements("provider").any {
                it.attribute("android:name") == INIT_PROVIDER_CLASS
            }

            if (!alreadyRegistered) {
                val authority = "${packageMetadata.packageName}.liquiddroid.init"
                application.appendChild("provider") {
                    setAttribute("android:name", INIT_PROVIDER_CLASS)
                    setAttribute("android:authorities", authority)
                    setAttribute("android:exported", "false")
                    setAttribute("android:initOrder", "999")
                }
            }

            // Write patch-time defaults as <meta-data> entries so the runtime reads them cleanly on first launch.
            val metaEntries = listOf(
                META_RECIPE to selectedRecipe,
                META_QUALITY to selectedQuality,
                META_REFRACTION to selectedRefraction.toString(),
                META_SHOW_MIXER to selectedShowMixer.toString(),
                META_SHOW_FPS to selectedShowFps.toString(),
            )

            for ((metaName, metaValue) in metaEntries) {
                val existing = application.children("meta-data").firstOrNull {
                    it.attribute("android:name") == metaName
                }
                if (existing != null) {
                    existing.setAttribute("android:value", metaValue)
                } else {
                    application.appendChild("meta-data") {
                        setAttribute("android:name", metaName)
                        setAttribute("android:value", metaValue)
                    }
                }
            }
        }
    }
}
