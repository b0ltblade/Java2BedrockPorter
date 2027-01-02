package com.mahi.java2bedrock.conversion

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Best-effort Java resource-pack porter.
 *
 * Stages 1-2 support common texture paths, pack metadata/icons, Java sound files
 * with simple sound-event definitions, and JSON language files. Java-only
 * semantics (models, blockstates, animation metadata, font providers, shaders,
 * OptiFine/CIT, etc.) are reported instead of being silently misrepresented.
 */
object PackConverter {
    private const val MAX_ENTRIES = 20_000
    private const val MAX_UNCOMPRESSED = 256L * 1024L * 1024L

    data class Result(
        val packName: String,
        val sourceVersion: String,
        val convertedTextures: Int,
        val convertedSounds: Int,
        val convertedLanguages: Int,
        val convertedFonts: Int,
        val convertedMiscAssets: Int,
        val convertedSkyFaces: Int,
        val convertedArmorTextures: Int,
        val convertedUiAtlases: Int,
        val convertedUiAssets: Int,
        val skippedFiles: Int,
        val warnings: List<String>
    )

    fun convert(input: InputStream, output: OutputStream, requestedName: String, guiBasePng: ByteArray? = null, portingStuffZip: ByteArray? = null, skySelection: String = "both", blockAnimationEnabled: Boolean = true, inventoryLayout: String = "bedrock", javaLayoutResourcesZip: ByteArray? = null, fixMenuButtonText: Boolean = false): Result {
        val files = linkedMapOf<String, ByteArray>()
        var total = 0L
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val safe = safePath(entry.name)?.takeUnless {
                        it.substringAfterLast('/').startsWith("._") ||
                            it.substringAfterLast('/') == ".DS_Store" ||
                            it.substringAfterLast('/').equals("Thumbs.db", true) ||
                            it.startsWith("__MACOSX/")
                    }
                    if (safe != null) {
                        val bytes = zip.readBytesBounded(MAX_UNCOMPRESSED - total)
                        total += bytes.size
                        if (total > MAX_UNCOMPRESSED) error("Pack is too large after extraction (limit: 256 MB).")
                        files[safe] = bytes
                        if (files.size > MAX_ENTRIES) error("Pack contains too many files (limit: $MAX_ENTRIES).")
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        require(files.isNotEmpty()) { "The selected ZIP contains no readable files." }

        val root = detectRoot(files) ?: error("Could not find a Java resource-pack root containing pack.mcmeta and assets/<namespace>/.")
        val meta = files["${root}pack.mcmeta"]
        val sourceVersion = detectPackFormat(meta)
        val warnings = linkedSetOf<String>()
        if (sourceVersion == "Unknown") warnings += "Could not read pack_format from pack.mcmeta."
        if (root.isNotEmpty()) warnings += "Removed the enclosing folder '${root.removeSuffix("/")}' from the source archive."

        val namespaces = files.keys.asSequence()
            .filter { it.startsWith("${root}assets/") }
            .mapNotNull { it.removePrefix("${root}assets/").substringBefore('/').takeIf(String::isNotBlank) }
            .distinct().toList()
        if (namespaces.any { it != "minecraft" }) {
            warnings += "Custom namespaces detected (${namespaces.filter { it != "minecraft" }.joinToString()}). Their files are retained in namespaced texture/sound paths where possible, but Java namespace behavior is not identical in Bedrock."
        }

        val bedrock = linkedMapOf<String, ByteArray>()
        val textureCount = convertTextures(files, root, bedrock, warnings)
        val grassCompatibilityCount = applyGrassTextureCompatibility(bedrock, warnings)
        val flipbookAnimationCount = convertFlipbookAnimations(files, root, bedrock, warnings, blockAnimationEnabled)
        val fireAtlasCount = createFireAtlas(bedrock)
        val particleAtlasFixCount = convertParticleAtlas(files, root, bedrock, warnings)
        // These advanced item/UI conversions read source assets directly and do not alter container conversion.
        val itemBackgroundFixCount = removeItemCornerColor(bedrock)
        val potionEffectIconCount = convertPotionEffectIcons(files, root, bedrock, warnings)
        val advancedIconCount = convertXpAndCrosshair(files, root, bedrock, warnings)
        val experienceAssetCount = convertExperienceBarAssets(files, root, bedrock, warnings)
        val potionTextureCount = generatePotionVariants(bedrock, warnings)
        val armorCount = convertArmor(files, root, bedrock, warnings)
        val bedTextureCount = convertBedTextures(files, root, bedrock, warnings)
        val portingUiCount: Int
        val containerUiCount: Int
        var adaptiveContainerUiCount = 0
        var fallbackUiCount = 0
        if (inventoryLayout == "java") {
            // Keep the regular support resources in Java mode too; omit only the
            // Bedrock-specific ui/ definitions, then install the Java UI set.
            portingUiCount = copyPortingStuff(portingStuffZip, bedrock, warnings, excludeBedrockContainerUi = true)
            containerUiCount = convertJavaContainerUi(files, root, bedrock, warnings, javaLayoutResourcesZip)
        } else {
            containerUiCount = convertContainerUi(files, root, bedrock, warnings)
            applyContainerFamilyAliases(bedrock)
            portingUiCount = copyPortingStuff(portingStuffZip, bedrock, warnings)
            applyFurnaceFamilyScreenAliases(bedrock)
            applyReferenceFallbackScreens(files, root, bedrock, warnings)
            adaptiveContainerUiCount = adaptPackContainerDefinitions(files, root, bedrock, warnings)
            removeCustomVillagerUi(bedrock)
            applyReferenceContainerPatches(bedrock, warnings)
            fallbackUiCount = ensureGenericContainerAssets(bedrock)
        }
        val splashCount = convertSplashes(files, root, bedrock, warnings)
        val aliasedPackUiCount = aliasPackUiTextures(files, root, bedrock)
        val hotbarLayerCount = if (inventoryLayout == "bedrock") ensureHotbarItemAboveSelection(bedrock, warnings) else 0
        val widgetUiCount = convertWidgetUiAssets(files, root, bedrock, warnings)
        val guiAtlasCount = convertGuiAtlas(files, root, bedrock, guiBasePng, warnings)
        val uiAssetCount = containerUiCount + fallbackUiCount + portingUiCount + widgetUiCount + hotbarLayerCount + aliasedPackUiCount + adaptiveContainerUiCount
        if (files.containsKey("${root}pack.png")) bedrock["pack_icon.png"] = files.getValue("${root}pack.png")

        val fontCount = convertFonts(files, root, bedrock, warnings)
        val miscCount = convertMiscAssets(files, root, bedrock, warnings)
        val titleLogoCount = convertTitleLogo(files, root, bedrock, warnings)
        val manifestSubpacks = JSONArray()
        val skyFaceCount = convertSky(files, root, bedrock, warnings, skySelection, manifestSubpacks)
        val soundResult = convertSounds(files, root, bedrock, warnings)
        val languageCount = convertLanguages(files, root, bedrock, warnings)

        if (files.keys.any { it.contains("/models/") || it.contains("/blockstates/") }) {
            warnings += "Java block/item models and blockstates were detected but are reserved for Stage 4; their geometry and behavior were not converted."
        }
        if (files.keys.any { it.endsWith(".ttf", true) || it.endsWith(".otf", true) || it.endsWith("/font/default.json") }) {
            warnings += "Java font provider definitions or scalable font files were detected. PNG font atlases are copied, but provider behavior is not directly portable to Bedrock."
        }
        if (files.keys.any { it.contains("/shaders/") }) warnings += "Java shader files were detected; Bedrock uses a different rendering pipeline."
        if (files.keys.any { it.contains("optifine/") || it.contains("citresewn/") || it.contains("mcpatcher/") }) {
            warnings += "OptiFine/CIT features were detected but are not directly supported by this converter."
        }
        if (files.keys.any { it.endsWith(".mcmeta", true) && !it.endsWith(".png.mcmeta", true) }) {
            warnings += "Non-texture Java .mcmeta metadata was detected. Only block texture animation metadata is converted; other metadata needs separate compatibility handling."
        }

        if (textureCount == 0) warnings += "No PNG textures were found in a recognized Java assets/<namespace>/textures directory."
        if (soundResult.first == 0 && files.keys.any { it.contains("/sounds/") }) {
            warnings += "Sound files were found but none could be mapped to a supported OGG sound definition."
        }

        removeObsoleteJavaAssets(bedrock, inventoryLayout == "bedrock")
        if (fixMenuButtonText) applyMenuButtonTextFix(bedrock, inventoryLayout, warnings)
        val packName = requestedName.ifBlank { "Converted Java Pack" }
        bedrock["manifest.json"] = createManifest(packName, sourceVersion, extractJavaDescription(meta), manifestSubpacks).toByteArray(Charsets.UTF_8)
        ZipOutputStream(output).use { out ->
            bedrock.forEach { (name, bytes) ->
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        return Result(packName, sourceVersion, textureCount, soundResult.first, languageCount, fontCount, miscCount, skyFaceCount, armorCount, guiAtlasCount, uiAssetCount, soundResult.second, warnings.toList())
    }

    private fun convertTextures(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        var converted = 0
        for ((path, bytes) in files) {
            val relative = path.removePrefix(root)
            if (!relative.startsWith("assets/")) continue
            val parts = relative.split('/')
            if (parts.size < 5 || parts[2] != "textures") continue
            if (!parts.last().endsWith(".png", true)) continue

            val namespace = parts[1]
            val category = parts[3]
            val tail = parts.drop(4).joinToString("/")
            // These legacy GUI assets are intentionally not emitted: villager UI stays native,
            // and blast furnace/smoker screens share the regular furnace UI assets.
            if (namespace == "minecraft" && category == "gui" && tail.startsWith("container/")) {
                val fileName = tail.substringAfterLast('/')
                if (fileName in setOf("villager.png", "villager2.png", "blast_furnace.png", "smoker.png")) continue
            }
            // Wearable armor has dedicated Bedrock filenames and is handled by convertArmor().
            if (namespace == "minecraft" && category == "models" && tail.startsWith("armor/")) continue
            val bedrockCategory = when (category) {
                "block", "blocks" -> "blocks"
                "item", "items" -> "items"
                "entity" -> "entity"
                "environment" -> "environment"
                "particle" -> "particle"
                "gui" -> "gui"
                "map" -> "map"
                "painting" -> "painting"
                "colormap" -> "colormap"
                "misc" -> "misc"
                "font" -> {
                    warnings += "Texture files under textures/font were not mapped because Java font atlases are not a direct Bedrock font conversion."
                    continue
                }
                else -> category
            }
            var targetTail = tail
            // Swim Pack Porter compatibility fixes for legacy Java texture names.
            if (bedrockCategory == "blocks") {
                targetTail = when (targetTail) {
                    "fire_layer_0.png" -> "fire_0.png"
                    "fire_layer_1.png" -> "fire_1.png"
                    // Normalize both modern and legacy Java grass texture names
                    // to the canonical Bedrock/Swim Porter filenames.
                    "grass_block_top.png" -> "grass_top.png"
                    "grass_block_side.png" -> "grass_side.png"
                    "grass_block_side_overlay.png" -> "grass_side_overlay.png"
                    "grass_block_snow.png" -> "grass_side_snowed.png"
                    else -> targetTail
                }
            }
            if (bedrockCategory == "gui" && targetTail == "widgets.png") targetTail = "gui.png"
            if (bedrockCategory == "painting" && targetTail == "paintings_kristoffer_zetterstrand.png") targetTail = "kz.png"
            if (bedrockCategory == "entity" && targetTail == "chest/normal_double.png") targetTail = "chest/double_normal.png"
            // Java 1.8.9 names the projectile texture arrow.png; Bedrock's vanilla
            // arrow entity resolves textures/entity/arrows. Keep the original path
            // and add the Bedrock-native alias after copying.
            val target = if (namespace == "minecraft") {
                "textures/$bedrockCategory/$targetTail"
            } else {
                "textures/$namespace/$bedrockCategory/$targetTail"
            }
            if (bedrock.putIfAbsent(target, bytes) != null) {
                warnings += "Texture path collision at $target; the first file was kept."
            } else {
                converted++
                if (namespace == "minecraft" && bedrockCategory == "entity" && targetTail == "arrow.png") {
                    bedrock.putIfAbsent("textures/entity/arrows.png", bytes)
                    bedrock.remove("textures/entity/arrow.png")
                }
                // Bedrock consumes block-destruction stages from environment.
                if (namespace == "minecraft" && bedrockCategory == "blocks" &&
                    targetTail.matches(Regex("destroy_stage_[0-9]+\\.png"))) {
                    bedrock["textures/environment/$targetTail"] = bytes
                }
            }
        }
        return converted
    }

    /**
     * Converts Java grass textures to Bedrock's separate placed/held grass assets.
     * The Java side PNG supplies the full-color dirt and its green channel; the
     * companion TGA supplies the alpha mask identifying the grass overlay.
     */
    /**
     * Reproduces Swim Pack Porter's grass-side conversion:
     * start with dirt, lower its non-transparent pixels to alpha=1, then
     * composite the Java grass-side overlay over it using nearest-neighbor
     * scaling and write the result as a 32-bit TGA.
     *
     * Modern grass_block_* names are normalized in convertTextures(); legacy
     * grass_* names already use the canonical paths below.
     */
    /**
     * Reproduces Swim Pack Porter's grass-side conversion:
     * copy dirt, set every non-transparent base pixel's alpha to 1, then
     * composite the grass-side overlay over it using nearest-neighbor scaling.
     * The result is written as a 32-bit TGA.
     *
     * Modern grass_block_* names are normalized in convertTextures(); legacy
     * grass_* names already use the canonical paths below.
     */
    /**
     * Independent grass-side conversion based on Swedeachu's open-source
     * Pack-Porter-Engine: render the source dirt base at 20% opacity, then
     * composite the source grass-side overlay at full opacity after nearest-
     * neighbour scaling. This replaces the previous direct grass_side-to-TGA
     * shortcut. Modern and legacy names are normalized before this stage.
     */
    /**
     * Preserve Java grass textures as separate Bedrock assets.
     * The supplied reference output copies grass_side, grass_side_overlay,
     * grass_side_snowed and grass_top unchanged; it does not composite dirt
     * and overlay into a TGA. Modern grass_block_* names are normalized earlier.
     */
    /**
     * Convert Java's separate grass-side overlay into Bedrock's alpha-masked
     * grass-side texture. Keep every RGB value from grass_side.png (including
     * the dirt pixels) and take only the alpha mask from grass_side_overlay.png.
     * Bedrock's vanilla terrain_texture.json uses overlay_color, which uses
     * this alpha channel to tint only the grass portion.
     */
    private fun applyGrassTextureCompatibility(
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        val sidePath = "textures/blocks/grass_side.png"
        val overlayPath = "textures/blocks/grass_side_overlay.png"
        val sideBytes = bedrock[sidePath] ?: return 0
        val overlayBytes = bedrock[overlayPath] ?: run {
            warnings += "Grass side texture was found without grass_side_overlay.png; its original alpha channel was retained."
            return 0
        }
        val side = BitmapFactory.decodeByteArray(sideBytes, 0, sideBytes.size)
        val overlayOriginal = BitmapFactory.decodeByteArray(overlayBytes, 0, overlayBytes.size)
        if (side == null || overlayOriginal == null) {
            side?.recycle()
            overlayOriginal?.recycle()
            warnings += "Could not decode grass_side.png or grass_side_overlay.png; original grass textures were retained."
            return 0
        }
        var overlay = overlayOriginal
        try {
            if (overlayOriginal.width != side.width || overlayOriginal.height != side.height) {
                overlay = Bitmap.createScaledBitmap(overlayOriginal, side.width, side.height, false)
            }
            val count = side.width * side.height
            val basePixels = IntArray(count)
            val maskPixels = IntArray(count)
            side.getPixels(basePixels, 0, side.width, 0, 0, side.width, side.height)
            overlay.getPixels(maskPixels, 0, side.width, 0, 0, side.width, side.height)
            for (i in 0 until count) {
                val maskAlpha = (maskPixels[i] ushr 24) and 0xff
                // Preserve source RGB even where alpha becomes zero: Bedrock's
                // overlay_color needs the hidden dirt RGB beneath transparent pixels.
                basePixels[i] = (basePixels[i] and 0x00ffffff) or (maskAlpha shl 24)
            }
            val output = Bitmap.createBitmap(side.width, side.height, Bitmap.Config.ARGB_8888)
            output.setPixels(basePixels, 0, side.width, 0, 0, side.width, side.height)
            bedrock[sidePath] = encodePng(output)
            output.recycle()
            return 1
        } finally {
            if (overlay !== overlayOriginal) overlay.recycle()
            overlayOriginal.recycle()
            side.recycle()
        }
    }


    private data class JavaAnimationFrame(val index: Int, val duration: Int)

    /**
     * Converts Java PNG sidecar animation metadata into Bedrock terrain-atlas
     * flipbooks. Bedrock flipbooks animate terrain atlas tiles; item-atlas
     * animations are not part of the documented flipbook system, so animated
     * item strips are reduced to their first frame instead of being stretched.
     */
    private fun convertFlipbookAnimations(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>,
        blockAnimationEnabled: Boolean
    ): Int {
        val entries = JSONArray()
        var converted = 0
        var unsupportedItems = 0
        var disabledBlockAnimations = 0
        var skipped = 0
        val sidecars = files.keys.filter { it.startsWith("${root}assets/") && it.endsWith(".png.mcmeta", true) }

        for (metaPath in sidecars) {
            val pngPath = metaPath.removeSuffix(".mcmeta")
            val relative = pngPath.removePrefix(root)
            val parts = relative.split('/')
            if (parts.size < 5 || parts[0] != "assets" || parts[2] != "textures") continue
            val namespace = parts[1]
            val sourceCategory = parts[3]
            val targetCategory = when (sourceCategory) {
                "block", "blocks" -> "blocks"
                "item", "items" -> "items"
                else -> continue
            }
            if (namespace != "minecraft") {
                warnings += "Animated texture '$relative' uses a custom Java namespace. Its Bedrock atlas registration cannot be inferred safely and was skipped."
                skipped++
                continue
            }
            val tail = parts.drop(4).joinToString("/")
            val targetTail = if (targetCategory == "blocks") when (tail) {
                "fire_layer_0.png" -> "fire_0.png"
                "fire_layer_1.png" -> "fire_1.png"
                else -> tail
            } else tail
            val targetPng = "textures/$targetCategory/$targetTail"
            val pngBytes = files[pngPath]
            if (pngBytes == null || !bedrock.containsKey(targetPng)) {
                warnings += "Animation metadata '$metaPath' has no converted PNG at '$targetPng'; its animation was skipped."
                skipped++
                continue
            }

            val source = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
            if (source == null) {
                warnings += "Could not decode animated texture '$relative'; its animation was skipped."
                skipped++
                continue
            }
            try {
                val metadata = JSONObject(String(files.getValue(metaPath), Charsets.UTF_8))
                val animation = metadata.optJSONObject("animation")
                if (animation == null) {
                    warnings += "Texture metadata '$metaPath' has no animation object; it was ignored."
                    skipped++
                    continue
                }
                val defaultDuration = animation.optInt("frametime", 1).coerceAtLeast(1)
                val frameWidth = animation.optInt("width", source.width).takeIf { it > 0 } ?: source.width
                val frameHeight = animation.optInt("height", frameWidth).takeIf { it > 0 } ?: frameWidth
                if (source.width % frameWidth != 0 || source.height % frameHeight != 0 ||
                    frameWidth != frameHeight || frameWidth > 4096) {
                    warnings += "Animated texture '$relative' uses non-square or invalid frame dimensions (${frameWidth}x$frameHeight); Bedrock flipbook conversion was skipped."
                    skipped++
                    continue
                }
                val columns = source.width / frameWidth
                val rows = source.height / frameHeight
                val frameCount = columns * rows
                if (frameCount < 2 || frameCount > 2048) {
                    warnings += "Animated texture '$relative' contains an unsupported number of frames ($frameCount); its animation was skipped."
                    skipped++
                    continue
                }

                val sourceFrames = animation.optJSONArray("frames")
                val frameSequence = mutableListOf<JavaAnimationFrame>()
                if (sourceFrames == null) {
                    for (index in 0 until frameCount) frameSequence += JavaAnimationFrame(index, defaultDuration)
                } else {
                    for (i in 0 until sourceFrames.length()) {
                        when (val frame = sourceFrames.opt(i)) {
                            is Number -> frameSequence += JavaAnimationFrame(frame.toInt(), defaultDuration)
                            is JSONObject -> {
                                val index = frame.optInt("index", -1)
                                val duration = frame.optInt("time", defaultDuration).coerceAtLeast(1)
                                if (index >= 0) frameSequence += JavaAnimationFrame(index, duration)
                            }
                        }
                    }
                }
                if (frameSequence.isEmpty() || frameSequence.any { it.index !in 0 until frameCount }) {
                    warnings += "Animated texture '$relative' contains an empty or out-of-range frame sequence; its animation was skipped."
                    skipped++
                    continue
                }

                if (targetCategory == "blocks" && !blockAnimationEnabled) {
                    val vanillaAnimatedBlocks = setOf(
                        "fire_layer_0.png", "fire_layer_1.png",
                        "water_still.png", "water_flow.png",
                        "lava_still.png", "lava_flow.png",
                        "portal.png", "end_portal.png",
                        "sea_lantern.png", "prismarine.png"
                    )
                    if (tail !in vanillaAnimatedBlocks) {
                        val first = frameSequence.first().index
                        val firstBitmap = Bitmap.createBitmap(source, (first % columns) * frameWidth, (first / columns) * frameHeight, frameWidth, frameHeight)
                        bedrock[targetPng] = encodePng(firstBitmap)
                        firstBitmap.recycle()
                        disabledBlockAnimations++
                        continue
                    }
                }

                if (targetCategory == "items") {
                    // Bedrock's documented flipbook registry targets terrain atlas
                    // tiles, not the item atlas. Keep the first Java animation frame
                    // as a correctly sized static item instead of a tall distorted icon.
                    val first = frameSequence.first().index
                    val firstBitmap = Bitmap.createBitmap(source, (first % columns) * frameWidth, (first / columns) * frameHeight, frameWidth, frameHeight)
                    bedrock[targetPng] = encodePng(firstBitmap)
                    firstBitmap.recycle()
                    unsupportedItems++
                    continue
                }

                if (frameWidth.toLong() * frameHeight.toLong() * frameCount.toLong() > 16_777_216L ||
                    frameHeight.toLong() * frameCount.toLong() > 16_384L) {
                    warnings += "Animated texture '$relative' is too large to safely repack into a Bedrock vertical frame strip; its animation was skipped."
                    skipped++
                    continue
                }
                // Bedrock's terrain flipbook frames are stored as a vertical strip.
                // Repack Java's row-major frame grid into that layout when needed.
                val verticalStrip = Bitmap.createBitmap(frameWidth, frameHeight * frameCount, Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(verticalStrip)
                val paint = android.graphics.Paint().apply {
                    isAntiAlias = false
                    isFilterBitmap = false
                    isDither = false
                }
                for (index in 0 until frameCount) {
                    val srcX = (index % columns) * frameWidth
                    val srcY = (index / columns) * frameHeight
                    val srcRect = android.graphics.Rect(srcX, srcY, srcX + frameWidth, srcY + frameHeight)
                    val dstRect = android.graphics.Rect(0, index * frameHeight, frameWidth, (index + 1) * frameHeight)
                    canvas.drawBitmap(source, srcRect, dstRect, paint)
                }
                val stripBytes = encodePng(verticalStrip)
                verticalStrip.recycle()

                val output = JSONObject()
                    .put("flipbook_texture", targetPng.removeSuffix(".png"))
                    .put("atlas_tile", targetTail.substringAfterLast('/').removeSuffix(".png"))
                val uniqueDurations = frameSequence.map { it.duration }.distinct()
                if (sourceFrames == null) {
                    output.put("ticks_per_frame", defaultDuration)
                } else if (uniqueDurations.size == 1) {
                    output.put("ticks_per_frame", uniqueDurations.first())
                    output.put("frames", JSONArray().also { array -> frameSequence.forEach { array.put(it.index) } })
                } else {
                    val unit = uniqueDurations.reduce(::greatestCommonDivisor).coerceAtLeast(1)
                    val expandedSize = frameSequence.sumOf { it.duration / unit }
                    if (expandedSize > 4096) {
                        warnings += "Animated texture '$relative' has too many timing repeats to represent safely in Bedrock; its animation was skipped."
                        skipped++
                        continue
                    }
                    output.put("ticks_per_frame", unit)
                    val outputFrames = JSONArray()
                    frameSequence.forEach { frame ->
                        repeat((frame.duration / unit).coerceAtLeast(1)) { outputFrames.put(frame.index) }
                    }
                    output.put("frames", outputFrames)
                }
                if (animation.has("interpolate")) output.put("blend_frames", animation.optBoolean("interpolate", false))
                bedrock[targetPng] = stripBytes
                entries.put(output)
                converted++
            } catch (e: Exception) {
                warnings += "Could not convert animation metadata '$metaPath': ${e.message ?: "invalid metadata"}."
                skipped++
            } finally {
                source.recycle()
            }
        }

        if (entries.length() > 0) {
            bedrock["textures/flipbook_textures.json"] = entries.toString(2).toByteArray(Charsets.UTF_8)
        }
        if (disabledBlockAnimations > 0) warnings += "$disabledBlockAnimations non-vanilla Java block animation(s) were flattened to their first frame because Block animation is turned off."
        if (unsupportedItems > 0) {
            warnings += "$unsupportedItems animated item texture(s) were kept as their first frame. Bedrock's documented flipbook_textures.json system targets the terrain atlas, not the item atlas."
        }
        if (skipped > 0) warnings += "$skipped Java texture animation(s) could not be represented safely in Bedrock flipbook metadata."
        return converted
    }

    /**
     * Bedrock's native mob-flame effect reads textures/flame_atlas.png.
     * Copy the already-converted Java inner fire layer directly to that exact
     * root textures path; Bedrock handles its native flame animation.
     */
    private fun createFireAtlas(bedrock: MutableMap<String, ByteArray>): Int {
        val fireBytes = bedrock["textures/blocks/fire_1.png"] ?: return 0
        bedrock["textures/flame_atlas.png"] = fireBytes.copyOf()
        return 1
    }

    private fun greatestCommonDivisor(a: Int, b: Int): Int {
        var x = a
        var y = b
        while (y != 0) {
            val remainder = x % y
            x = y
            y = remainder
        }
        return x.coerceAtLeast(1)
    }

    /**
     * Align Java 1.8.9 hit/critical frames with the Bedrock particle atlas.
     * The supplied reference images show eight 8x8 cells across x=0..63 at y=72.
     * They alternate between the source cells at (8,32) and (16,32).
     * Scale the operation for high-resolution resource packs.
     */
    private fun convertParticleAtlas(files: Map<String, ByteArray>, root: String, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>): Int {
        val bytes = files[root + "assets/minecraft/textures/particle/particles.png"] ?: return 0
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false }
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (source == null) { warnings += "The Java particles.png atlas could not be decoded; particle alignment was skipped."; return 0 }
        if (source.width != source.height || source.width < 128 || source.width % 128 != 0 || source.height < 128) {
            source.recycle(); warnings += "The Java particles.png atlas is not a supported square 128-based atlas; particle alignment was skipped."; return 0
        }
        val scale = source.width / 128
        val output = source.copy(Bitmap.Config.ARGB_8888, true)
        if (output == null) { source.recycle(); warnings += "Could not create an editable particles.png atlas."; return 0 }
        val canvas = android.graphics.Canvas(output)
        val paint = android.graphics.Paint().apply { isAntiAlias = false; isFilterBitmap = false; isDither = false }
        // Clear the complete destination strip before rebuilding it. Otherwise the
        // original particle cells remain underneath transparent pixels in the new frames.
        canvas.save()
        canvas.clipRect(0, 72 * scale, 64 * scale, 80 * scale)
        canvas.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        canvas.restore()
        for (frame in 0 until 8) {
            val sourceX = (if (frame % 2 == 0) 8 else 16) * scale
            val sourceY = 32 * scale
            val destinationX = frame * 8 * scale
            val destinationY = 72 * scale
            val src = android.graphics.Rect(sourceX, sourceY, sourceX + 8 * scale, sourceY + 8 * scale)
            val dst = android.graphics.Rect(destinationX, destinationY, destinationX + 8 * scale, destinationY + 8 * scale)
            canvas.drawBitmap(source, src, dst, paint)
        }
        bedrock["textures/particle/particles.png"] = encodePng(output)
        output.recycle(); source.recycle()
        return 1
    }
    /** Blast furnace and smoker intentionally use the regular furnace UI assets. */
    private fun applyContainerFamilyAliases(bedrock: MutableMap<String, ByteArray>) {
        listOf(
            "textures/gui/newgui/blast_furnace.png",
            "textures/gui/newgui/smoker.png",
            "textures/gui/newgui/blast_furnace_arrow.png",
            "textures/gui/newgui/blast_furnace_flame.png",
            "textures/gui/newgui/smoker_arrow.png",
            "textures/gui/newgui/smoker_flame.png"
        ).forEach { bedrock.remove(it) }
    }

    /**
     * Draw the selected-slot frame below the item icon without changing either texture.
     * Vanilla HUD JSON assigns layer 8 to the selection image and layer 3 to the item icon.
     * This minimal override lowers only the selection image to layer 2.
     */
    private fun ensureHotbarItemAboveSelection(
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        val defsPath = "ui/_ui_defs.json"
        val defsBytes = bedrock[defsPath]
        if (defsBytes == null) {
            warnings += "Could not register the minimal HUD hotbar layer override because ui/_ui_defs.json is missing."
            return 0
        }
        return try {
            val defs = JSONObject(String(defsBytes, Charsets.UTF_8))
            val uiDefs = defs.optJSONArray("ui_defs") ?: JSONArray()
            val hudPath = "ui/hud_screen.json"
            var registered = false
            for (i in 0 until uiDefs.length()) {
                if (uiDefs.optString(i) == hudPath) { registered = true; break }
            }
            if (!registered) uiDefs.put(hudPath)
            defs.put("ui_defs", uiDefs)
            bedrock[defsPath] = defs.toString(2).toByteArray(Charsets.UTF_8)
            bedrock[hudPath] = "{\"namespace\":\"hud\",\"hotbar_slot_selected_image\":{\"layer\":2}}".toByteArray(Charsets.UTF_8)
            1
        } catch (e: Exception) {
            warnings += "Could not register the minimal HUD hotbar layer override: " + (e.message ?: "invalid UI definitions") + "."
            0
        }
    }
    /**
     * Merges Java's plain-text splash lines into the bundled Bedrock splashes.json.
     * Existing Bedrock entries and the canMerge setting are preserved.
     */
    private fun convertSplashes(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        val javaBytes = files["${root}assets/minecraft/texts/splashes.txt"]
            ?: files.entries.firstOrNull { it.key.startsWith("${root}assets/") && it.key.endsWith("/texts/splashes.txt") }?.value
            ?: return 0
        val javaLines = javaBytes.toString(Charsets.UTF_8)
            .removePrefix("\uFEFF")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        if (javaLines.isEmpty()) return 0

        val splashPath = bedrock.keys.firstOrNull { it == "splashes.json" } 
            ?: bedrock.keys.firstOrNull { it.endsWith("/splashes.json") }
            ?: run {
                warnings += "Java splashes.txt was found, but the bundled Porting_resources.zip has no splashes.json to merge into."
                return 0
            }
        val json = runCatching { JSONObject(bedrock.getValue(splashPath).toString(Charsets.UTF_8)) }.getOrNull()
        if (json == null) {
            warnings += "The bundled $splashPath could not be parsed; Java splash texts were not added."
            return 0
        }
        val entries = json.optJSONArray("splashes") ?: JSONArray()
        val known = linkedSetOf<String>()
        for (i in 0 until entries.length()) {
            val value = entries.optString(i, "")
            if (value.isNotBlank()) known += value
        }
        var added = 0
        for (line in javaLines) {
            if (known.add(line)) {
                entries.put(line)
                added++
            }
        }
        json.put("splashes", entries)
        json.remove("canMerge")
        bedrock[splashPath] = json.toString(2).toByteArray(Charsets.UTF_8)
        return added
    }

    private fun copyPortingStuff(archiveBytes: ByteArray?, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>, excludeBedrockContainerUi: Boolean = false): Int {
        if (archiveBytes == null) {
            warnings += "Porting resources ZIP was not bundled; Bedrock UI definitions and support assets were not copied."
            return 0
        }
        var copied = 0
        var total = 0L
        ZipInputStream(archiveBytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val path = safePath(entry.name)
                    if (path != null && path != "gui.png" &&
                        !(excludeBedrockContainerUi && (
                            path.startsWith("ui/") ||
                            path == "textures/gui/newgui/anvil-arrow.png" ||
                            path == "textures/gui/newgui/anvil-plus.png" ||
                            path.startsWith("textures/gui/newgui/beacon/") ||
                            path.startsWith("textures/ui/recipe_book_")
                        )) &&
                        !path.substringAfterLast('/').equals("Thumbs.db", true) &&
                        !path.substringAfterLast('/').startsWith("._") &&
                        !path.startsWith("__MACOSX/")) {
                        val bytes = zip.readBytesBounded(MAX_UNCOMPRESSED - total)
                        total += bytes.size
                        if (total > MAX_UNCOMPRESSED) error("Porting resources ZIP exceeds the 256 MB extraction safety limit.")
                        if (bedrock.putIfAbsent(path, bytes) == null) copied++
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        if (copied == 0) warnings += "Porting resources ZIP was present but contained no usable UI support files."
        return copied
    }

    /** Exact Java widgets.png button crops verified against the manual Bedrock pack. */
    private fun convertWidgetUiAssets(files: Map<String, ByteArray>, root: String, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>): Int {
        val bytes = files["${root}assets/minecraft/textures/gui/widgets.png"] ?: return 0
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (bitmap == null) {
            warnings += "Could not decode widgets.png for Bedrock menu-button texture extraction."
            return 0
        }
        val crops = linkedMapOf(
            "textures/ui/button_borderless_dark.png" to 66,
            "textures/ui/button_borderless_darkhover.png" to 86,
            "textures/ui/button_borderless_darkpressed.png" to 86,
            "textures/ui/button_borderless_darkpressednohover.png" to 46,
            "textures/ui/button_borderless_light.png" to 66,
            "textures/ui/button_borderless_lighthover.png" to 86,
            "textures/ui/button_borderless_lightpressed.png" to 86,
            "textures/ui/button_borderless_lightpressednohover.png" to 46,
            "textures/ui/pocket_button_default.png" to 66,
            "textures/ui/pocket_button_hover.png" to 86,
            "textures/ui/pocket_button_pressed.png" to 86,
            "textures/ui/disabledButtonNoBorder.png" to 46,
            "textures/ui/recipe_book_button_borderless_light.png" to 66,
            "textures/ui/recipe_book_button_borderless_lighthover.png" to 86,
            "textures/ui/recipe_book_button_borderless_lightpressed.png" to 86,
            "textures/ui/recipe_book_button_borderless_lightpressednohover.png" to 46,
            "textures/ui/recipe_book_dark_button.png" to 66,
            "textures/ui/recipe_book_dark_button_pressed.png" to 86,
            "textures/ui/recipe_book_light_button.png" to 66,
            "textures/ui/recipe_book_light_button_pressed.png" to 86
        )
        var count = 0
        for ((target, y) in crops) {
            if (bitmap.width < 200 || bitmap.height < y + 20) continue
            val crop = Bitmap.createBitmap(bitmap, 0, y, 200, 20)
            bedrock.putIfAbsent(target, encodePng(crop))
            crop.recycle()
            count++
        }
        if (bitmap.width >= 24 && bitmap.height >= 46) {
            val crop = Bitmap.createBitmap(bitmap, 0, 22, 24, 24)
            val selectedSlotPng = encodePng(crop)
            bedrock.putIfAbsent("textures/ui/cell_image_invert.png", selectedSlotPng)
            // Both Pocket UI highlight assets use the Java selected-slot frame from widgets.png.
            bedrock["textures/ui/pocket_ui_highlight_slot.png"] = selectedSlotPng
            bedrock["textures/ui/pocket_ui_highlight_selected_slot.png"] = selectedSlotPng
            crop.recycle()
            count += 3
        }
        // Reuse the exact nine-slice metadata used by button_borderless_dark.json.
        val borderlessButtonJson = bedrock["textures/ui/button_borderless_dark.json"]
        if (borderlessButtonJson != null) {
            listOf(
                "textures/ui/disabledButtonNoBorder.json",
                "textures/ui/pocket_button_hover.json",
                "textures/ui/pocket_button_pressed.json"
            ).forEach { target ->
                bedrock[target] = borderlessButtonJson
                count++
            }
        } else {
            warnings += "Could not create button JSON sidecars because textures/ui/button_borderless_dark.json was not found."
        }
        if (bitmap.width > 0 && bitmap.height > 0) {
            val crop = Bitmap.createBitmap(bitmap, 0, 0, 1, 1)
            val png = encodePng(crop)
            bedrock.putIfAbsent("textures/ui/focus_border_selected.png", png)
            bedrock.putIfAbsent("textures/ui/focus_border_white.png", png)
            crop.recycle()
            count += 2
        }
        bitmap.recycle()
        return count
    }

    /** Converts Java container backgrounds to the canvas dimensions used in the manual port. */
    private fun hasSourceTextureForContainer(files: Map<String, ByteArray>, root: String, fileName: String): Boolean {
        val bytes = files["${root}assets/minecraft/textures/gui/container/$fileName"] ?: return false
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
        bitmap.recycle()
        return true
    }

    private fun convertContainerUi(files: Map<String, ByteArray>, root: String, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>): Int {
        val prefix = "${root}assets/minecraft/textures/gui/container/"
        val mappings = listOf(
            Triple("anvil.png", "anvil.png", 176 to 166),
            Triple("beacon.png", "beacon.png", 230 to 219),
            Triple("cartography_table.png", "cartography_table.png", 176 to 166),
            Triple("brewing_stand.png", "brewing_stand.png", 176 to 166),
            Triple("crafting_table.png", "crafting_table.png", 176 to 166),
            Triple("dispenser.png", "dispenser.png", 176 to 166),
            Triple("enchanting_table.png", "enchanting_table.png", 176 to 166),
            Triple("furnace.png", "furnace.png", 176 to 166),
            Triple("grindstone.png", "grindstone.png", 176 to 166),
            Triple("loom.png", "loom.png", 176 to 166),
            Triple("smithing.png", "smithing.png", 176 to 166),
            Triple("stonecutter.png", "stonecutter.png", 176 to 166),
            Triple("crafter.png", "crafter.png", 176 to 166),
            Triple("hopper.png", "hopper.png", 176 to 133),
            Triple("horse.png", "horse.png", 176 to 166),
            Triple("inventory.png", "inventory.png", 176 to 166),
            Triple("shulker_box.png", "shulker_box.png", 176 to 167),
            Triple("generic_54.png", "large_chest.png", 176 to 222)
        )
        var count = 0
        for ((sourceName, targetName, dimensions) in mappings) {
            val bytes = files[prefix + sourceName] ?: continue
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
            val width = dimensions.first
            val height = dimensions.second
            if (bitmap.width < width || bitmap.height < height) {
                warnings += "Container texture $sourceName is smaller than the manual-port canvas $width x $height; it was skipped."
                bitmap.recycle()
                continue
            }
            val crop = Bitmap.createBitmap(bitmap, 0, 0, width, height)
            if (sourceName == "brewing_stand.png") {
                // Build the fuel-slot graphic from this Java pack's own anvil slot crop.
                // The reference layout places it at (16, 16); no reference-pack pixels
                // are embedded in the converter.
                val anvilBytes = files[prefix + "anvil.png"]
                val anvil = anvilBytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                val editable = crop.copy(Bitmap.Config.ARGB_8888, true)
                if (anvil != null && anvil.width >= 44 && anvil.height >= 64 && editable != null) {
                    val fuelSlot = Bitmap.createBitmap(anvil, 26, 46, 18, 18)
                    val paint = android.graphics.Paint().apply {
                        isAntiAlias = false
                        isFilterBitmap = false
                        isDither = false
                    }
                    android.graphics.Canvas(editable).drawBitmap(fuelSlot, 16f, 16f, paint)
                    bedrock["textures/gui/newgui/$targetName"] = encodePng(editable)
                    fuelSlot.recycle()
                } else {
                    bedrock["textures/gui/newgui/$targetName"] = encodePng(crop)
                    warnings += "Could not build the brewing fuel slot from this Java pack's anvil.png; the background was kept without the fuel-slot patch."
                }
                editable?.recycle()
                anvil?.recycle()
            } else {
                bedrock["textures/gui/newgui/$targetName"] = encodePng(crop)
            }
            crop.recycle()
            bitmap.recycle()
            count++
        }
        val horseBytes = files[prefix + "horse.png"]
        if (horseBytes != null) {
            val horseBitmap = BitmapFactory.decodeByteArray(horseBytes, 0, horseBytes.size)
            if (horseBitmap != null) {
                if (horseBitmap.width >= 97 && horseBitmap.height >= 220) {
                    val horseChest = Bitmap.createBitmap(horseBitmap, 0, 166, 90, 54)
                    bedrock["textures/gui/newgui/horse_chest.png"] = encodePng(horseChest)
                    horseChest.recycle()
                    count++
                }
                if (horseBitmap.width >= 176 && horseBitmap.height >= 166) {
                    val horseCanvas = Bitmap.createBitmap(horseBitmap, 0, 0, 176, 166)
                        .copy(Bitmap.Config.ARGB_8888, true)
                    val anvilBytes = files[prefix + "anvil.png"]
                    val anvil = anvilBytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    if (horseCanvas != null && anvil != null && anvil.width >= 44 && anvil.height >= 64) {
                        val armorSlot = Bitmap.createBitmap(anvil, 26, 46, 18, 18)
                        val paint = android.graphics.Paint().apply {
                            isAntiAlias = false
                            isFilterBitmap = false
                            isDither = false
                        }
                        // Horse armor is the equipment slot directly below the saddle.
                        android.graphics.Canvas(horseCanvas).drawBitmap(armorSlot, 7f, 34f, paint)
                        bedrock["textures/gui/newgui/horse.png"] = encodePng(horseCanvas)
                        armorSlot.recycle()
                        count++
                    } else {
                        warnings += "Could not composite the horse armor slot because the Java horse or anvil canvas was unavailable."
                    }
                    horseCanvas?.recycle()
                    anvil?.recycle()
                }
                horseBitmap.recycle()
            }
        }
        val genericBytes = files[prefix + "generic_54.png"]
        if (genericBytes != null) {
            val generic = BitmapFactory.decodeByteArray(genericBytes, 0, genericBytes.size)
            if (generic != null) {
                if (generic.width >= 176 && generic.height >= 222) {
                    // Reassemble the compact small-chest layout from three
                    // source bands: rows 0..70, 126..139, and 140..221.
                    // This row mapping was pixel-verified against all five reference
                    // ports and avoids the pack-dependent separator-line artifacts.
                    val sourcePixels = IntArray(176 * 222)
                    generic.getPixels(sourcePixels, 0, 176, 0, 0, 176, 222)
                    val targetPixels = IntArray(176 * 167)
                    val segments = arrayOf(
                        intArrayOf(0, 0, 71),
                        intArrayOf(126, 71, 14),
                        intArrayOf(140, 85, 82)
                    )
                    for ((sourceY, targetY, height) in segments) {
                        System.arraycopy(sourcePixels, sourceY * 176, targetPixels, targetY * 176, height * 176)
                    }
                    val smallChest = Bitmap.createBitmap(176, 167, Bitmap.Config.ARGB_8888)
                    smallChest.setPixels(targetPixels, 0, 176, 0, 0, 176, 167)
                    bedrock["textures/gui/newgui/small_chest.png"] = encodePng(smallChest)
                    // Legacy Java packs commonly reuse the small-chest canvas for
                    // shulker containers. Only preserve a dedicated shulker texture
                    // when the pack actually supplies one.
                    if (!hasSourceTextureForContainer(files, root, "shulker_box.png")) {
                        bedrock["textures/gui/newgui/shulker_box.png"] =
                            bedrock.getValue("textures/gui/newgui/small_chest.png")
                        count++
                    }
                    smallChest.recycle()
                    count++
                } else {
                    warnings += "generic_54.png is too small to create the manual-port small_chest.png and large_chest.png canvases."
                }
                generic.recycle()
            }
        }
        // Java 1.8.9 furnace indicators: these regions sit outside the 176x166 canvas.
        val furnaceBytes = files[prefix + "furnace.png"]
        if (furnaceBytes != null) {
            val furnace = BitmapFactory.decodeByteArray(furnaceBytes, 0, furnaceBytes.size)
            if (furnace != null) {
                if (furnace.width >= 200 && furnace.height >= 30) {
                    val flame = Bitmap.createBitmap(furnace, 176, 0, 14, 14)
                    bedrock["textures/gui/newgui/furnace_flame.png"] = encodePng(flame)
                    flame.recycle()
                    val arrow = Bitmap.createBitmap(furnace, 176, 14, 24, 16)
                    bedrock["textures/gui/newgui/furnace_arrow.png"] = encodePng(arrow)
                    arrow.recycle()
                    count += 2
                }
                furnace.recycle()
            }
        }
        // Java 1.8.9 brewing indicators are separate atlas regions, not standalone files.
        val brewingBytes = files[prefix + "brewing_stand.png"]
        if (brewingBytes != null) {
            val brewing = BitmapFactory.decodeByteArray(brewingBytes, 0, brewingBytes.size)
            if (brewing != null) {
                if (brewing.width >= 197 && brewing.height >= 33) {
                    val arrow = Bitmap.createBitmap(brewing, 176, 0, 9, 28)
                    bedrock["textures/gui/newgui/brewing_arrow.png"] = encodePng(arrow)
                    arrow.recycle()
                    // Extract only the Java 1.8.9 bubble artwork. It has no fuel-progress
                    // texture, so do not emit a transparent override: Bedrock keeps its
                    // native brewing fuel bar.
                    val bubbles = Bitmap.createBitmap(brewing, 185, 0, 12, 29)
                    bedrock["textures/gui/newgui/brewing_bubbles.png"] = encodePng(bubbles)
                    bubbles.recycle()
                    count += 2
                }
                brewing.recycle()
            }
        }
        // The previous coordinates sampled the villager panel background, not trade arrows.
        // Leave these optional icons to the native UI controls rather than emitting incorrect crops.


        // Creative inventory pieces are separate regions in Java 1.8.9's GUI atlases.
        val tabsBytes = files[prefix + "creative_inventory/tabs.png"]
        if (tabsBytes != null) {
            val tabs = BitmapFactory.decodeByteArray(tabsBytes, 0, tabsBytes.size)
            if (tabs != null) {
                val tabIds = listOf("1", "2", "3", "4", "6", "7")
                // Pixel-matched to the supplied reference pack: the inactive tab
                // is the top Java tab with its lower 9 rows removed, three left-inner
                // columns trimmed, then four transparent rows retained at the bottom.
                // Active tabs use their own atlas positions, lose columns 12..14,
                // and rows 4..8 from the middle. No scaling/interpolation is used.
                val activeTabX = intArrayOf(0, 28, 56, 84, 28, 140)
                if (tabs.width >= 168 && tabs.height >= 64) {
                    val offSource = IntArray(28 * 32)
                    tabs.getPixels(offSource, 0, 28, 0, 0, 28, 32)
                    val offPixels = IntArray(25 * 27)
                    for (y in 0 until 23) {
                        var outX = 0
                        for (x in 0 until 28) {
                            if (x in 3..5) continue
                            offPixels[y * 25 + outX] = offSource[y * 28 + x]
                            outX++
                        }
                    }
                    val off = Bitmap.createBitmap(25, 27, Bitmap.Config.ARGB_8888)
                    off.setPixels(offPixels, 0, 25, 0, 0, 25, 27)
                    for (i in tabIds.indices) {
                        bedrock["textures/gui/newgui/creative_tab_${tabIds[i]}.png"] = encodePng(off)

                        val activeX = activeTabX[i]
                        if (activeX + 28 <= tabs.width) {
                            val activeSource = IntArray(28 * 32)
                            tabs.getPixels(activeSource, 0, 28, activeX, 32, 28, 32)
                            val activePixels = IntArray(25 * 27)
                            var outY = 0
                            for (y in 0 until 32) {
                                if (y in 4..8) continue
                                var outX = 0
                                for (x in 0 until 28) {
                                    if (x in 12..14) continue
                                    activePixels[outY * 25 + outX] = activeSource[y * 28 + x]
                                    outX++
                                }
                                outY++
                            }
                            val on = Bitmap.createBitmap(25, 27, Bitmap.Config.ARGB_8888)
                            on.setPixels(activePixels, 0, 25, 0, 0, 25, 27)
                            bedrock["textures/gui/newgui/creative_tab_${tabIds[i]}_on.png"] = encodePng(on)
                            on.recycle()
                        }
                        count += 2
                    }
                    off.recycle()
                }
                if (tabs.width >= 244 && tabs.height >= 15) {
                    val scroller = Bitmap.createBitmap(tabs, 232, 0, 12, 15)
                    bedrock["textures/gui/newgui/creative_scroller.png"] = encodePng(scroller)
                    bedrock["textures/gui/newgui/creative_scroller.json"] =
                        """{"nineslice_size":[1,7,1,7],"base_size":[12,15]}""".toByteArray(Charsets.UTF_8)
                    scroller.recycle()
                    count += 2
                }
                tabs.recycle()
            }
        }

        // Build the generic fallback panel from the Java crafting-table container artwork.
        val fallbackCraftingBytes = files[prefix + "crafting_table.png"]
        if (fallbackCraftingBytes != null) {
            val fallbackCrafting = BitmapFactory.decodeByteArray(fallbackCraftingBytes, 0, fallbackCraftingBytes.size)
            if (fallbackCrafting != null) {
                val panel = createFallbackPanel(fallbackCrafting, 176, 166)
                if (panel != null) {
                    bedrock["textures/gui/newgui/fallback_panel.png"] = encodePng(panel)
                    panel.recycle(); count++
                } else warnings += "Could not assemble fallback_panel.png from the Java crafting_table.png."
                fallbackCrafting.recycle()
            }
        } else warnings += "This Java pack has no crafting_table.png; fallback_panel.png was not generated."

        val creativeItemsBytes = files[prefix + "creative_inventory/tab_items.png"]
        if (creativeItemsBytes != null) {
            val creativeItems = BitmapFactory.decodeByteArray(creativeItemsBytes, 0, creativeItemsBytes.size)
            if (creativeItems != null) {
                if (creativeItems.width >= 195 && creativeItems.height >= 136) {
                    val panel = createCornerPatch(creativeItems, 195, 136)
                    if (panel != null) {
                        bedrock["textures/gui/newgui/creative_panel.png"] = encodePng(panel)
                        panel.recycle()
                        count++
                    }
                    val track = Bitmap.createBitmap(creativeItems, 174, 17, 14, 112)
                    bedrock["textures/gui/newgui/creative_track.png"] = encodePng(track)
                    track.recycle()
                    count++
                } else {
                    warnings += "Could not assemble creative_panel.png: tab_items.png is smaller than the 195x136 source region."
                }
                creativeItems.recycle()
            }
        }

        // Exact Java atlas crops verified against the supplied reference pack.
        fun extractCrop(sourceName: String, x: Int, y: Int, width: Int, height: Int, targetName: String) {
            val bytes = files[prefix + sourceName] ?: return
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
            if (bitmap.width < x + width || bitmap.height < y + height) {
                warnings += "Could not extract $targetName from $sourceName: source atlas is smaller than the required crop."
                bitmap.recycle()
                return
            }
            val crop = Bitmap.createBitmap(bitmap, x, y, width, height)
            bedrock["textures/gui/newgui/$targetName"] = encodePng(crop)
            crop.recycle()
            bitmap.recycle()
            count++
        }
        extractCrop("anvil.png", 176, 0, 28, 21, "anvil_error.png")
        extractCrop("anvil.png", 0, 166, 110, 16, "anvil_field.png")
        extractCrop("beacon.png", 90, 220, 18, 18, "beacon_confirm.png")
        extractCrop("beacon.png", 112, 220, 18, 18, "beacon_cancel.png")
        extractCrop("creative_inventory/tab_items.png", 8, 17, 18, 18, "creative_slot.png")
        extractCrop("anvil.png", 26, 46, 18, 18, "fallback_slot.png")
        // Horse armor has no corresponding Java 1.8.9 slot; reuse the same Java-derived slot frame.
        bedrock["textures/gui/newgui/fallback_slot.png"]?.let { bedrock["textures/gui/newgui/horse_armor_slot.png"] = it; count++ }
        // This is the Java furnace output-slot crop; in four of the five
        // reference packs it is pixel-identical to the crafting-table crop.
        // Restore the Java furnace progress arrow in the newgui asset directory.
        extractCrop("furnace.png", 176, 14, 24, 16, "furnace_arrow.png")
        extractCrop("furnace.png", 111, 30, 26, 26, "fallback_output_slot.png")
        // 11th 18x18 slot in the 9-column grid: row 2, column 2 (zero-based x=25, y=101).
        extractCrop("furnace.png", 25, 101, 18, 18, "fallback_inventory_slot.png")
        extractCrop("enchanting_table.png", 0, 223, 16, 16, "enchanting_level_1.png")
        extractCrop("enchanting_table.png", 16, 223, 16, 16, "enchanting_level_2.png")
        extractCrop("enchanting_table.png", 32, 223, 16, 16, "enchanting_level_3.png")
        extractCrop("enchanting_table.png", 0, 239, 16, 16, "enchanting_level_1_off.png")
        extractCrop("enchanting_table.png", 16, 239, 16, 16, "enchanting_level_2_off.png")
        extractCrop("enchanting_table.png", 32, 239, 16, 16, "enchanting_level_3_off.png")

        // Keep these four descriptors byte-identical to the reference ports, including trailing LF.
        // Extra beacon/enchanting UI assets used by the reference Bedrock ports.
        // JSON descriptors are copied verbatim; PNG artwork is cropped from this
        // Java pack's own atlases and intentionally stays in textures/ui/.
        val extraUiDescriptors = linkedMapOf(
            "beacon_button_locked.json" to """{
  "nineslice_size": 1,
  "base_size": [
    22,
    22
  ]
}""" + "\n",
            "enchanting_dark_background.json" to """{
  "nineslice_size": 1,
  "base_size": [
    108,
    19
  ]
}""" + "\n",
            "enchanting_active_background_with_hover_text.json" to """{
  "nineslice_size": 1,
  "base_size": [
    108,
    19
  ]
}""" + "\n",
            "enchanting_active_background.json" to """{
  "nineslice_size": 1,
  "base_size": [
    108,
    19
  ]
}""" + "\n"
        )
        for ((name, json) in extraUiDescriptors) {
            bedrock["textures/ui/$name"] = json.toByteArray(Charsets.UTF_8)
            count++
        }
        fun extractExtraUiCrop(sourceName: String, x: Int, y: Int, width: Int, height: Int, targetName: String) {
            val bytes = files[prefix + sourceName] ?: return
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
            if (bitmap.width < x + width || bitmap.height < y + height) {
                warnings += "Could not extract textures/ui/$targetName from $sourceName: source atlas is too small."
                bitmap.recycle()
                return
            }
            val crop = Bitmap.createBitmap(bitmap, x, y, width, height)
            bedrock["textures/ui/$targetName"] = encodePng(crop)
            crop.recycle()
            bitmap.recycle()
            count++
        }
        extractExtraUiCrop("beacon.png", 0, 219, 22, 22, "beacon_button_default.png")
        extractExtraUiCrop("beacon.png", 22, 219, 22, 22, "beacon_button_pressed.png")
        extractExtraUiCrop("beacon.png", 44, 219, 22, 22, "beacon_button_locked.png")
        extractExtraUiCrop("beacon.png", 66, 219, 22, 22, "beacon_button_hover.png")
        extractExtraUiCrop("enchanting_table.png", 0, 185, 108, 19, "enchanting_dark_background.png")
        extractExtraUiCrop("enchanting_table.png", 0, 204, 108, 19, "enchanting_active_background_with_hover_text.png")
        extractExtraUiCrop("enchanting_table.png", 0, 166, 108, 19, "enchanting_active_background.png")
        return count
    }

    /**
     * Mirrors the reference pack's fallback strategy: when a Java container
     * background is absent, remove only our custom screen-content variable
     * override and leave Bedrock's native screen/control tree in place. Then
     * add the same small panel-property overrides used by the reference pack.
     *
     * Screens with a Java background are deliberately left untouched.
     */
    /**
     * Applies the reference pack's per-screen fallback strategy while preserving
     * native Bedrock screen/control routing and dedicated container layouts.
     */
    /**
     * Moves Java-pack UI support textures into the converter's stable newgui
     * namespace. The Java packs often carry small JSON nine-slice descriptors
     * beside these images; copy those too so custom UI controls remain adaptive.
     */
    private fun aliasPackUiTextures(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>
    ): Int {
        var copied = 0
        val sourcePrefix = "${root}assets/minecraft/textures/gui/container/"
        for ((path, bytes) in files) {
            if (!path.startsWith(sourcePrefix)) continue
            val relative = path.removePrefix(sourcePrefix)
            if (relative.contains("villager", true) || relative.contains("trade", true)) continue
            if (!relative.endsWith(".png", true) && !relative.endsWith(".json", true)) continue
            val target = "textures/gui/newgui/$relative"
            if (bedrock.putIfAbsent(target, bytes) == null) copied++
        }
        // Also alias any support-archive assets that still use the old directory.
        for ((path, bytes) in bedrock.toMap()) {
            val oldPrefix = "textures/ui/packs_java/"
            if (!path.startsWith(oldPrefix)) continue
            val relative = path.removePrefix(oldPrefix)
            if (!relative.endsWith(".png", true) && !relative.endsWith(".json", true)) continue
            val target = "textures/gui/newgui/$relative"
            if (bedrock.putIfAbsent(target, bytes) == null) copied++
        }
        return copied
    }

    /**
     * Adapts the shared Java-container UI definitions to the actual assets in
     * the selected Java pack. Optional screens and controls are only registered
     * when their source artwork exists; absent features fall back to native
     * Bedrock screens rather than leaving references to missing textures.
     */
    private fun adaptPackContainerDefinitions(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        fun hasSourceTexture(fileName: String): Boolean {
            val bytes = files["${root}assets/minecraft/textures/gui/container/$fileName"] ?: return false
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
            bitmap.recycle()
            return true
        }
        fun hasUiTexture(name: String): Boolean {
            val bytes = bedrock["textures/gui/newgui/$name.png"] ?: return false
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
            bitmap.recycle()
            return true
        }
        fun removeRecursively(value: Any?, keysToRemove: Set<String>) {
            when (value) {
                is JSONObject -> {
                    val keys = mutableListOf<String>()
                    val iterator = value.keys()
                    while (iterator.hasNext()) keys += iterator.next()
                    for (key in keys) {
                        if (key in keysToRemove) value.remove(key) else removeRecursively(value.opt(key), keysToRemove)
                    }
                }
                is JSONArray -> for (i in 0 until value.length()) removeRecursively(value.opt(i), keysToRemove)
            }
        }
        fun rewriteLegacyUiPaths(value: Any?): Boolean {
            var changed = false
            when (value) {
                is JSONObject -> {
                    val keys = mutableListOf<String>()
                    val iterator = value.keys()
                    while (iterator.hasNext()) keys += iterator.next()
                    for (key in keys) {
                        val child = value.opt(key)
                        if (child is String && child.startsWith("textures/ui/packs_java/")) {
                            val replacement = "textures/gui/newgui/" + child.removePrefix("textures/ui/packs_java/")
                            val pngPath = if (replacement.endsWith(".png")) replacement else "$replacement.png"
                            if (pngPath in bedrock) {
                                value.put(key, replacement.removeSuffix(".png"))
                                changed = true
                            }
                        } else if (rewriteLegacyUiPaths(child)) changed = true
                    }
                }
                is JSONArray -> {
                    for (i in 0 until value.length()) {
                        val child = value.opt(i)
                        if (child is String && child.startsWith("textures/ui/packs_java/")) {
                            val replacement = "textures/gui/newgui/" + child.removePrefix("textures/ui/packs_java/")
                            val pngPath = if (replacement.endsWith(".png")) replacement else "$replacement.png"
                            if (pngPath in bedrock) {
                                value.put(i, replacement.removeSuffix(".png"))
                                changed = true
                            }
                        } else if (rewriteLegacyUiPaths(child)) changed = true
                    }
                }
            }
            return changed
        }

        val definitionsPath = "ui/container_screens.json"
        val definitionsBytes = bedrock[definitionsPath]
        var changedCount = 0
        if (definitionsBytes != null) {
            val definitions = runCatching { JSONObject(definitionsBytes.toString(Charsets.UTF_8)) }.getOrNull()
            if (definitions != null) {
                val optionalDefinitions = linkedMapOf(
                    "cartography_table.png" to listOf("cartography_table_bg", "cartography_table_panel"),
                    "grindstone.png" to listOf("grindstone_bg", "grindstone_panel"),
                    "smithing.png" to listOf("smithing_bg", "smithing_panel"),
                    "crafter.png" to listOf(
                        "crafter_bg",
                        "crafter_panel",
                        "crafter_slot@redstone.crafter_enabled_slot_template",
                        "crafter_disabled_button@redstone.crafter_disabled_slot"
                    )
                )
                for ((sourceName, definitionNames) in optionalDefinitions) {
                    if (!hasSourceTexture(sourceName)) {
                        definitionNames.forEach { definitions.remove(it) }
                    }
                }

                // Blast furnace and smoker reuse the complete regular furnace background definition.
                val furnaceBackground = definitions.optJSONObject("furnace_bg")
                if (furnaceBackground != null) {
                    for (name in listOf("blast_furnace_bg", "smoker_bg")) {
                        definitions.put(name, JSONObject(furnaceBackground.toString()))
                    }
                }
                if (!hasSourceTexture("furnace.png")) {
                    listOf("furnace_bg", "blast_furnace_bg", "smoker_bg").forEach { name ->
                        definitions.optJSONObject(name)?.put("texture", "textures/gui/newgui/fallback_panel")
                    }
                }

                // The legacy villager UI is intentionally not adapted; Bedrock owns that screen.
                val hasVillager = false
                if (!hasVillager) {
                    listOf(
                        "villager_bg",
                        "villager_panel@common.root_panel",
                        "trade_slot_bg",
                        "trade_slot_1@trade2.ingredient_1_item_slot",
                        "trade_slot_2@trade2.ingredient_2_item_slot",
                        "trade_slot_result@trade2.result_item_slot",
                        "trade_row",
                        "trade_scroll_inner@common.root_panel",
                        "trade_selector",
                        "trade_tier",
                        "trade_toggle@trade2.trade_toggle",
                        "trade_toggle_checked",
                        "trade_toggle_holder",
                        "trade_toggle_stack",
                        "trade_toggle_unchecked",
                        "villager_scroller"
                    ).forEach { definitions.remove(it) }
                    bedrock.remove("ui/trade_2_screen.json")
                    warnings += "No visible Java villager container texture was found; custom villager/trade UI definitions were omitted."
                } else {
                    if (!hasSourceTexture("villager2.png")) {
                        definitions.remove("villager_panel@common.root_panel")
                    }
                    if (!hasUiTexture("villager_button") ||
                        !hasUiTexture("villager_button_hover") ||
                        !hasUiTexture("villager_button_disabled")) {
                        val buttonTextureKeys = setOf(
                            "$" + "default_button_texture",
                            "$" + "hover_button_texture",
                            "$" + "pressed_button_texture",
                            "$" + "locked_button_texture",
                            "$" + "default_texture",
                            "$" + "hover_texture",
                            "$" + "pressed_texture",
                            "$" + "pressed_no_hover_texture",
                            "$" + "locked_texture"
                        )
                        removeRecursively(definitions.opt("villager_panel@common.root_panel"), buttonTextureKeys)
                        removeRecursively(definitions.opt("trade_toggle@trade2.trade_toggle"), buttonTextureKeys)
                    }
                    if (!hasUiTexture("villager_scroller")) {
                        removeRecursively(definitions, setOf("$" + "scroll_box_mouse_image_control"))
                    }
                }

                // Never use Java-extracted creative search artwork. Keep the native
                // Bedrock search field and remove any stale custom definition/references.
                definitions.remove("creative_search_field")
                fun removeCreativeSearchReferences(value: Any?) {
                    when (value) {
                        is JSONObject -> {
                            val keys = mutableListOf<String>()
                            val iterator = value.keys()
                            while (iterator.hasNext()) keys += iterator.next()
                            for (key in keys) {
                                if ((key == "$" + "text_background_default" ||
                                     key == "$" + "text_background_hover") &&
                                    value.optString(key) == "b0ltblade.creative_search_field") {
                                    value.remove(key)
                                } else removeCreativeSearchReferences(value.opt(key))
                            }
                        }
                        is JSONArray -> for (i in 0 until value.length()) removeCreativeSearchReferences(value.opt(i))
                    }
                }
                removeCreativeSearchReferences(definitions)
                if (!hasUiTexture("tint")) {
                    val tradeSlot = definitions.optJSONObject("trade_slot_bg")
                    tradeSlot?.remove("red_tint")
                    removeRecursively(definitions, setOf("red_tint"))
                }
                if (!hasUiTexture("creative_toggle_off") ||
                    !hasUiTexture("creative_toggle_on") ||
                    !hasUiTexture("creative_toggle_off_hover") ||
                    !hasUiTexture("creative_toggle_on_hover")) {
                    val toggleTextureKeys = setOf(
                        "$" + "default_texture",
                        "$" + "hover_texture",
                        "$" + "pressed_texture",
                        "$" + "pressed_no_hover_texture",
                        "$" + "unchecked_locked_texture",
                        "$" + "checked_locked_texture"
                    )
                    removeRecursively(definitions.opt("furnace_filter_toggle_holder"), toggleTextureKeys)
                    removeRecursively(definitions.opt("creative_tab_content"), toggleTextureKeys)
                    removeRecursively(definitions.opt("furnace_tab_content"), toggleTextureKeys)
                }

                // These are Bedrock-native equivalents for optional villager
                // progress/arrow artwork not present in legacy Java GUI atlases.
                val villagerFallbacks = mapOf(
                    "textures/gui/newgui/villager_arrow" to "textures/ui/arrow_active",
                    "textures/gui/newgui/villager_arrow_out" to "textures/ui/arrow_active",
                    "textures/gui/newgui/villager_xp_bg" to "textures/ui/experiencebarempty",
                    "textures/gui/newgui/villager_xp_current" to "textures/ui/experiencebarfull",
                    "textures/gui/newgui/villager_xp_result" to "textures/ui/experiencebarfull"
                )
                fun replaceVillagerFallbacks(value: Any?): Boolean {
                    var changed = false
                    when (value) {
                        is JSONObject -> {
                            val keys = mutableListOf<String>()
                            val iterator = value.keys()
                            while (iterator.hasNext()) keys += iterator.next()
                            for (key in keys) {
                                val child = value.opt(key)
                                if (child is String && villagerFallbacks.containsKey(child)) {
                                    value.put(key, villagerFallbacks.getValue(child))
                                    changed = true
                                } else if (replaceVillagerFallbacks(child)) changed = true
                            }
                        }
                        is JSONArray -> {
                            for (i in 0 until value.length()) {
                                val child = value.opt(i)
                                if (child is String && villagerFallbacks.containsKey(child)) {
                                    value.put(i, villagerFallbacks.getValue(child))
                                    changed = true
                                } else if (replaceVillagerFallbacks(child)) changed = true
                            }
                        }
                    }
                    return changed
                }
                if (replaceVillagerFallbacks(definitions)) changedCount++
                if (rewriteLegacyUiPaths(definitions)) changedCount++
                bedrock[definitionsPath] = definitions.toString(2).toByteArray(Charsets.UTF_8)
                changedCount++

                // A 276px villager2 canvas is required by the newer custom trade
                // screen stack. If a legacy 176px villager pack receives that
                // screen from the support archive, drop only that incompatible
                // override and let Bedrock provide its native trade layout.
                if (!hasSourceTexture("villager2.png")) {
                    val tradeScreenPath = "ui/trade_2_screen.json"
                    val tradeScreenBytes = bedrock[tradeScreenPath]
                    val tradeScreen = tradeScreenBytes?.let {
                        runCatching { JSONObject(it.toString(Charsets.UTF_8)) }.getOrNull()
                    }
                    if (tradeScreen != null && tradeScreen.toString().contains("b0ltblade.villager_panel")) {
                        bedrock.remove(tradeScreenPath)
                        warnings += "The custom 276px villager trade screen was omitted because this pack only provides the legacy villager texture."
                    }
                }
            } else {
                warnings += "Could not parse ui/container_screens.json for pack-specific container adaptation."
            }
        }

        // The base container.json is a second layer of the UI system. Adapt
        // its Java-specific backgrounds as well, while retaining the native
        // control trees and focus bindings for containers without source artwork.
        val baseContainerPath = "ui/container_screens.json"
        val baseContainerBytes = bedrock[baseContainerPath]
        if (baseContainerBytes != null) {
            val baseContainer = runCatching {
                JSONObject(baseContainerBytes.toString(Charsets.UTF_8))
            }.getOrNull()
            if (baseContainer != null) {
                val backgroundSources = mapOf(
                    "anvil_bg" to "anvil.png",
                    "beacon_bg" to "beacon.png",
                    "brewing_stand_bg" to "brewing_stand.png",
                    "crafting_table_bg" to "crafting_table.png",
                    "dispenser_bg" to "dispenser.png",
                    "enchanting_bg" to "enchanting_table.png",
                    "furnace_bg" to "furnace.png",
                    "grindstone_bg" to "grindstone.png",
                    "cartography_table_bg" to "cartography_table.png",
                    "smithing_bg" to "smithing.png",
                    "crafter_bg" to "crafter.png",
                    "hopper_bg" to "hopper.png",
                    "horse_bg" to "horse.png",
                    "inventory_bg" to "inventory.png"
                )
                val missingBackgrounds = mutableSetOf<String>()
                for ((definition, sourceName) in backgroundSources) {
                    if (!hasSourceTexture(sourceName)) {
                        val background = baseContainer.optJSONObject(definition) ?: continue
                        background.put("texture", "textures/gui/newgui/fallback_panel")
                        missingBackgrounds += "b0ltblade.$definition"
                    }
                }
                if (missingBackgrounds.isNotEmpty()) {
                    fun patchMissingBackgrounds(value: Any?) {
                        when (value) {
                            is JSONObject -> {
                                val keys = mutableListOf<String>()
                                val iterator = value.keys()
                                while (iterator.hasNext()) keys += iterator.next()
                                for (key in keys) {
                                    val child = value.opt(key)
                                    if (child is String && child in missingBackgrounds) {
                                        value.put(key, "b0ltblade.fallback_panel")
                                        if (key == "$" + "dialog_background") {
                                            value.put("$" + "background_images", "b0ltblade.fallback_cell")
                                        }
                                    } else {
                                        patchMissingBackgrounds(child)
                                    }
                                }
                            }
                            is JSONArray -> for (i in 0 until value.length()) patchMissingBackgrounds(value.opt(i))
                        }
                    }
                    patchMissingBackgrounds(baseContainer)
                    warnings += "Container JSON backgrounds were adapted to fallback panels for missing Java textures: " +
                        missingBackgrounds.joinToString()
                }
                if (rewriteLegacyUiPaths(baseContainer) || missingBackgrounds.isNotEmpty()) {
                    bedrock[baseContainerPath] = baseContainer.toString(2).toByteArray(Charsets.UTF_8)
                    changedCount++
                }
            } else {
                warnings += "Could not parse ui/container_screens.json for pack-specific container adaptation."
            }
        }

        // Both specialized furnace containers intentionally share the furnace screen file.
        val containerJsonPath = "ui/container_screens.json"
        bedrock[containerJsonPath]?.let { bytes ->
            val json = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
            if (json != null) {
                fun aliasFurnaceScreen(value: Any?) {
                    when (value) {
                        is JSONObject -> {
                            val keys = mutableListOf<String>()
                            val iterator = value.keys()
                            while (iterator.hasNext()) keys += iterator.next()
                            for (key in keys) {
                                val child = value.opt(key)
                                if (child is String && (child.contains("blast_furnace_screen") || child.contains("smoker_screen"))) {
                                    value.put(key, child.replace("blast_furnace_screen", "furnace_screen").replace("smoker_screen", "furnace_screen"))
                                } else aliasFurnaceScreen(child)
                            }
                        }
                        is JSONArray -> for (i in 0 until value.length()) aliasFurnaceScreen(value.opt(i))
                    }
                }
                aliasFurnaceScreen(json)
                bedrock[containerJsonPath] = json.toString(2).toByteArray(Charsets.UTF_8)
                changedCount++
            }
        }

        // Keep the registration file in sync with the adaptive definition file.
        val defsPath = "ui/_ui_defs.json"
        val defsBytes = bedrock[defsPath]
        if (defsBytes != null && definitionsBytes != null) {
            val uiDefs = runCatching { JSONObject(defsBytes.toString(Charsets.UTF_8)) }.getOrNull()
            if (uiDefs != null) {
                val list = uiDefs.optJSONArray("ui_defs") ?: JSONArray().also { uiDefs.put("ui_defs", it) }
                val wanted = "ui/container_screens.json"
                if ((0 until list.length()).none { list.optString(it) == wanted }) {
                    list.put(wanted)
                    bedrock[defsPath] = uiDefs.toString(2).toByteArray(Charsets.UTF_8)
                    changedCount++
                }
            }
        }

        // Rewrite only paths for which a newgui asset now exists; other vanilla
        // Bedrock UI texture paths are intentionally left unchanged.
        for ((path, bytes) in bedrock.toMap()) {
            if (!path.startsWith("ui/") || !path.endsWith(".json")) continue
            val json = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull() ?: continue
            var uiChanged = rewriteLegacyUiPaths(json)
            if (uiChanged) {
                bedrock[path] = json.toString(2).toByteArray(Charsets.UTF_8)
                changedCount++
            }
        }
        return changedCount
    }

    /** Reuse the regular furnace screen tree for blast furnace and smoker. */
    private fun applyFurnaceFamilyScreenAliases(bedrock: MutableMap<String, ByteArray>) {
        val furnaceScreen = bedrock["ui/furnace_screen.json"] ?: return
        bedrock["ui/blast_furnace_screen.json"] = furnaceScreen
        bedrock["ui/smoker_screen.json"] = furnaceScreen
    }

    /** Leaves all villager/trade screens to Bedrock's native UI, regardless of Java assets. */
    private fun removeCustomVillagerUi(bedrock: MutableMap<String, ByteArray>) {
        fun removeKeys(value: Any?) {
            when (value) {
                is JSONObject -> {
                    val keys = mutableListOf<String>()
                    val iterator = value.keys()
                    while (iterator.hasNext()) keys += iterator.next()
                    for (key in keys) {
                        if (key.contains("villager", true) || key.contains("trade", true)) value.remove(key)
                        else removeKeys(value.opt(key))
                    }
                }
                is JSONArray -> for (i in 0 until value.length()) removeKeys(value.opt(i))
            }
        }
        val definitionsPath = "ui/container_screens.json"
        bedrock[definitionsPath]?.let { bytes ->
            runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()?.let { json ->
                removeKeys(json)
                bedrock[definitionsPath] = json.toString(2).toByteArray(Charsets.UTF_8)
            }
        }
        val defsPath = "ui/_ui_defs.json"
        bedrock[defsPath]?.let { bytes ->
            runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()?.let { json ->
                val list = json.optJSONArray("ui_defs")
                if (list != null) {
                    for (i in list.length() - 1 downTo 0) {
                        val entry = list.optString(i)
                        if (entry.contains("villager", true) || entry.contains("trade", true)) list.remove(i)
                    }
                    bedrock[defsPath] = json.toString(2).toByteArray(Charsets.UTF_8)
                }
            }
        }
        val uiFiles = bedrock.keys.filter { path ->
            path.startsWith("ui/") && path.endsWith(".json") &&
                (path.substringAfterLast('/').contains("villager", true) ||
                 path.substringAfterLast('/').contains("trade", true))
        }
        uiFiles.forEach { bedrock.remove(it) }
        val uiTextures = bedrock.keys.filter { path ->
            path.startsWith("textures/gui/") &&
                (path.substringAfterLast('/').contains("villager", true) ||
                 path.substringAfterLast('/').contains("trade", true))
        }
        uiTextures.forEach { bedrock.remove(it) }
    }

    private fun applyReferenceFallbackScreens(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ) {
        fun hasJavaTexture(fileName: String): Boolean {
            val bytes = bedrock["textures/gui/newgui/${fileName.removeSuffix(".png")}.png"] ?: return false
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
            bitmap.recycle()
            return true
        }

        fun patchFallbackPanel(
            screenPath: String,
            screenDefinition: String,
            panelDefinition: String,
            namespace: String
        ) {
            val bytes = bedrock[screenPath] ?: return
            val json = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull() ?: return
            json.remove(screenDefinition)
            json.put(panelDefinition, JSONObject()
                .put("$" + "dialog_background", "b0ltblade.fallback_panel")
                .put("$" + "background_images", "b0ltblade.fallback_cell"))
            json.put("namespace", namespace)
            bedrock[screenPath] = json.toString(2).toByteArray(Charsets.UTF_8)
            warnings += "No Java background texture for $namespace; native screen controls were retained with reference-style fallback panel/slots."
        }

        if (!hasJavaTexture("cartography_table.png")) {
            patchFallbackPanel("ui/cartography_screen.json", "cartography_screen", "cartography_panel", "cartography")
        }
        if (!hasJavaTexture("smithing.png")) {
            patchFallbackPanel("ui/smithing_table_screen.json", "smithing_table_screen", "smithing_table_panel", "smithing_table")
            // The reference pack supplies a second independent screen JSON for smithing 2.
            bedrock["ui/smithing_table_2_screen.json"] = JSONObject()
                .put("namespace", "smithing_table_2")
                .put("smithing_table_panel", JSONObject()
                    .put("$" + "dialog_background", "b0ltblade.fallback_panel")
                    .put("$" + "background_images", "b0ltblade.fallback_cell"))
                .toString(2).toByteArray(Charsets.UTF_8)
            warnings += "Added the reference-style fallback definition for smithing_table_2_screen.json."
        }
        if (!hasJavaTexture("grindstone.png")) {
            patchFallbackPanel("ui/grindstone_screen.json", "grindstone_screen", "grindstone_panel", "grindstone")
        }
        if (!hasJavaTexture("loom.png")) {
            val path = "ui/loom_screen.json"
            val json = bedrock[path]?.let { runCatching { JSONObject(it.toString(Charsets.UTF_8)) }.getOrNull() }
            if (json != null) {
                json.remove("loom_screen")
                bedrock[path] = json.toString(2).toByteArray(Charsets.UTF_8)
                warnings += "No visible Java background for loom; native screen controls were retained with reference-style fallback definitions."
            }
        }
        if (!hasJavaTexture("stonecutter.png")) {
            val path = "ui/stonecutter_screen.json"
            val json = bedrock[path]?.let { runCatching { JSONObject(it.toString(Charsets.UTF_8)) }.getOrNull() }
            if (json != null) {
                json.remove("stonecutter_screen")
                bedrock[path] = json.toString(2).toByteArray(Charsets.UTF_8)
                warnings += "No visible Java background for stonecutter; native screen controls were retained with reference-style fallback definitions."
            }
        }
        if (!hasJavaTexture("crafter.png")) {
            val path = "ui/redstone_screen.json"
            val json = bedrock[path]?.let { runCatching { JSONObject(it.toString(Charsets.UTF_8)) }.getOrNull() }
            if (json != null) {
                json.remove("crafter_screen")
                json.put("panel_crafter", JSONObject()
                    .put("$" + "dialog_background", "b0ltblade.fallback_panel")
                    .put("$" + "background_images", "b0ltblade.fallback_cell"))
                bedrock[path] = json.toString(2).toByteArray(Charsets.UTF_8)
                warnings += "No visible Java background for crafter; reference-style fallback panel/slots were applied."
            }
        }

        // Use the existing small-chest layout for shulker boxes. This keeps the
        // native chest controls and avoids a separate shulker fallback panel.
        runCatching {
            val path = "ui/chest_screen.json"
            val json = bedrock[path]?.let { JSONObject(it.toString(Charsets.UTF_8)) } ?: return@runCatching
            val screen = json.optJSONObject("shulker_box_screen") ?: return@runCatching
            val variables = screen.optJSONArray("variables") ?: return@runCatching
            for (i in 0 until variables.length()) {
                val variable = variables.optJSONObject(i) ?: continue
                if (variable.optString("requires") == "$" + "desktop_screen") {
                    variable.put("$" + "screen_content", "b0ltblade.small_chest_panel")
                } else if (variable.optString("requires") == "$" + "pocket_screen") {
                    variable.put("$" + "screen_content", "pocket_containers.small_chest_panel")
                }
            }
            bedrock[path] = json.toString(2).toByteArray(Charsets.UTF_8)
            warnings += "Shulker boxes reuse the existing small-chest screen layout; no separate shulker fallback panel is generated."
        }

        // Brewing has a dedicated layout so its fuel slot, ingredient and bottles retain
        // their correct positions. Replace only missing visuals, not the layout or bindings.
        if (!hasJavaTexture("brewing_stand.png")) {
            val path = "ui/container_screens.json"
            val json = bedrock[path]?.let { runCatching { JSONObject(it.toString(Charsets.UTF_8)) }.getOrNull() }
            if (json != null) {
                json.optJSONObject("brewing_stand_bg")?.put("texture", "textures/gui/newgui/fallback_panel")
                val panel = json.optJSONObject("brewing_stand_panel")
                fun patchBrewingSlots(value: Any?) {
                    if (value is JSONObject) {
                        val keys = mutableListOf<String>()
                        val iterator = value.keys()
                        while (iterator.hasNext()) keys += iterator.next()
                        for (key in keys) {
                            val child = value.opt(key)
                            if (key == "ingredient@common.container_item" ||
                                key == "fuel@common.container_item" ||
                                key == "item@common.container_item") {
                                (child as? JSONObject)?.put("$" + "background_images", "b0ltblade.fallback_cell")
                            }
                            patchBrewingSlots(child)
                        }
                    } else if (value is JSONArray) {
                        for (i in 0 until value.length()) patchBrewingSlots(value.opt(i))
                    }
                }
                patchBrewingSlots(panel)
                bedrock[path] = json.toString(2).toByteArray(Charsets.UTF_8)
                warnings += "No visible Java brewing-stand background; retained the dedicated brewing layout and applied fallback slots."
            }
        }
    }

    /** Bundles generic panel/slot art so absent Java container textures do not need a fallback ZIP. */
    /** Applies small layout corrections verified against the supplied reference pack. */
    private fun applyReferenceContainerPatches(bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>) {
        val path = "ui/container_screens.json"
        val bytes = bedrock[path]
        if (bytes != null) {
            val json = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
            if (json != null) {
                val brewingPanel = json.optJSONObject("brewing_stand_panel")
                fun visitBrewing(value: Any?) {
                    if (value is JSONObject) {
                        val keys = mutableListOf<String>()
                        val iterator = value.keys()
                        while (iterator.hasNext()) keys += iterator.next()
                        for (key in keys) {
                            val child = value.opt(key)
                            if (key == "bottles" && child is JSONObject) {
                                child.put("offset", JSONArray().put(55).put(45))
                            } else {
                                visitBrewing(child)
                            }
                        }
                    } else if (value is JSONArray) {
                        for (i in 0 until value.length()) visitBrewing(value.opt(i))
                    }
                }
                visitBrewing(brewingPanel)

                // Match the reference pack's lighter recipe-cell renderer. The old
                // support JSON added six conditional image layers to every recipe cell.
                json.put("furnace_cell_images", JSONObject()
                    .put("type", "panel")
                    .put("controls", JSONArray()
                        .put(JSONObject().put("engine_cell@furnace.recipe_container_cell_images",
                            JSONObject().put("layer", 1)))
                        .put(JSONObject().put("pack_cell", JSONObject()
                            .put("type", "image")
                            .put("texture", "textures/gui/newgui/creative_slot")
                            .put("size", JSONArray().put("100%").put("100%"))
                            .put("layer", 2)
                            .put("bindings", JSONArray().put(JSONObject()
                                .put("binding_name", "(#container_item_background_texture = 'textures/ui/recipe_book_item_bg')")
                                .put("binding_name_override", "#visible")
                                .put("binding_type", "collection")
                                .put("binding_collection_name", "$" + "item_collection_name")
                                .put("binding_condition", "always")))))))

                // The reference pack uses Bedrock's native furnace filter toggle and
                // native search-field backgrounds; the support ZIP's custom toggle
                // textures do not exist in the converted pack and render magenta.
                val furnaceTab = json.optJSONObject("furnace_tab_content")
                fun patchFurnaceTab(value: Any?) {
                    if (value is JSONObject) {
                        val keys = mutableListOf<String>()
                        val iterator = value.keys()
                        while (iterator.hasNext()) keys += iterator.next()
                        for (key in keys) {
                            val child = value.opt(key)
                            if (key == "filter_toggle_holder@b0ltblade.furnace_filter_toggle_holder") {
                                value.remove(key)
                                value.put("filter_toggle_holder@furnace.filter_toggle_holder", child)
                            } else {
                                if (key == "text_edit_control@common.text_edit_control" && child is JSONObject) {
                                    child.remove("$" + "text_background_default")
                                    child.remove("$" + "text_background_hover")
                                }
                                patchFurnaceTab(child)
                            }
                        }
                    } else if (value is JSONArray) {
                        for (i in 0 until value.length()) patchFurnaceTab(value.opt(i))
                    }
                }
                patchFurnaceTab(furnaceTab)
                json.remove("furnace_filter_toggle_holder")
                json.remove("furnace_filter_off_icon")
                json.remove("furnace_filter_on_icon")

                // Replace the reference pack's red overlay tint with the native Bedrock
                // red recipe-book image. Preserve alpha (0.4) so its intended translucency
                // remains unchanged; remove only the tint/recolour operation.
                fun patchUncraftableRecipeTint(value: Any?) {
                    if (value is JSONObject) {
                        val keys = mutableListOf<String>()
                        val iterator = value.keys()
                        while (iterator.hasNext()) keys += iterator.next()
                        for (key in keys) {
                            val child = value.opt(key)
                            if (key == "uncraftable_tint" && child is JSONObject) {
                                child.put("texture", "textures/ui/recipe_book_red_button")
                                child.remove("color")
                            } else {
                                patchUncraftableRecipeTint(child)
                            }
                        }
                    } else if (value is JSONArray) {
                        for (i in 0 until value.length()) patchUncraftableRecipeTint(value.opt(i))
                    }
                }
                patchUncraftableRecipeTint(json)

                // The prepared support JSON intentionally has empty placeholders in
                // creative_cell_images. The reference pack's uncraftable_tint control
                // must be created here (not merely patched if it already exists).
                val creativeCellImages = json.optJSONObject("creative_cell_images")
                    ?: JSONObject().also { json.put("creative_cell_images", it) }
                val creativeCellControls = creativeCellImages.optJSONArray("controls")
                    ?: JSONArray().also { creativeCellImages.put("controls", it) }
                val uncraftableRedControl = JSONObject().put("uncraftable_tint", JSONObject()
                    .put("type", "image")
                    .put("texture", "textures/ui/recipe_book_red_button")
                    .put("keep_ratio", false)
                    .put("size", JSONArray().put("100%").put("100%"))
                    .put("alpha", 0.4)
                    .put("layer", 3)
                    .put("bindings", JSONArray().put(JSONObject()
                        .put("binding_name", "(#container_item_background_texture = 'textures/ui/recipe_book_red_button')")
                        .put("binding_name_override", "#visible")
                        .put("binding_type", "collection")
                        .put("binding_collection_name", "$" + "item_collection_name")
                        .put("binding_condition", "always"))))
                var uncraftableRedIndex = -1
                for (i in 0 until creativeCellControls.length()) {
                    val wrapper = creativeCellControls.optJSONObject(i) ?: continue
                    if (wrapper.has("uncraftable_tint")) {
                        uncraftableRedIndex = i
                        break
                    }
                }
                if (uncraftableRedIndex >= 0) {
                    creativeCellControls.put(uncraftableRedIndex, uncraftableRedControl)
                } else {
                    creativeCellControls.put(uncraftableRedControl)
                }

                // Inventory and crafting recipe tabs use the native search-field treatment
                // that fixed the furnace search bar. Their custom search/toggle textures
                // are not generated by this converter, so do not reference those missing assets.
                fun patchInventoryAndCraftingRecipeUi(value: Any?) {
                    if (value is JSONObject) {
                        val keys = mutableListOf<String>()
                        val iterator = value.keys()
                        while (iterator.hasNext()) keys += iterator.next()
                        for (key in keys) {
                            val child = value.opt(key)
                            if (key.startsWith("text_edit_control@common.text_edit_control") && child is JSONObject) {
                                child.remove("$" + "text_background_default")
                                child.remove("$" + "text_background_hover")
                            } else if (key.startsWith("filter_toggle@crafting.filter_toggle") && child is JSONObject) {
                                value.remove(key)
                                child.remove("$" + "default_texture")
                                child.remove("$" + "hover_texture")
                                child.remove("$" + "pressed_texture")
                                child.remove("$" + "pressed_no_hover_texture")
                                child.remove("$" + "unchecked_locked_texture")
                                child.remove("$" + "checked_locked_texture")
                                child.remove("$" + "unchecked_image")
                                child.remove("$" + "checked_image")
                                value.put(key, child)
                            } else if (key == "name_field@anvil.text_edit_control" && child is JSONObject) {
                                // Match main: preserve the normal Bedrock text-edit control and
                                // only adjust the text viewport to fit the extracted Java field.
                                child.put("offset", JSONArray().put(62).put(22))
                                child.put("size", JSONArray().put(103).put(12))
                            } else {
                                patchInventoryAndCraftingRecipeUi(child)
                            }
                        }
                    } else if (value is JSONArray) {
                        for (i in 0 until value.length()) patchInventoryAndCraftingRecipeUi(value.opt(i))
                    }
                }
                patchInventoryAndCraftingRecipeUi(json)

                // The supplied reference pack places the survival inventory's 2x2
                // crafting grid and output 10px left and 8px lower than the support ZIP.
                val survivalTop = json.optJSONObject("survival_top")
                val controls = survivalTop?.optJSONArray("controls")
                if (controls != null) {
                    for (i in 0 until controls.length()) {
                        val wrapper = controls.optJSONObject(i) ?: continue
                        wrapper.optJSONObject("crafting_label")?.put("offset", JSONArray().put(86).put(16))
                        wrapper.optJSONObject("crafting_grid@b0ltblade.crafting_grid_2x2")
                            ?.put("offset", JSONArray().put(87).put(25))
                        wrapper.optJSONObject("crafting_output@b0ltblade.output_small")
                            ?.put("offset", JSONArray().put(143).put(35))
                    }
                }
                bedrock[path] = json.toString(2).toByteArray(Charsets.UTF_8)
            }
        }

        // The support ZIP contains an expanded furnace-screen override that is
        // heavier than the supplied reference pack. Keep the native right panel and
        // recipe-book panel definitions, but remove the extra screen variables.
        val furnacePath = "ui/furnace_screen.json"
        val furnaceBytes = bedrock[furnacePath]
        if (furnaceBytes != null) {
            val furnaceJson = runCatching { JSONObject(furnaceBytes.toString(Charsets.UTF_8)) }.getOrNull()
            val screen = furnaceJson?.optJSONObject("furnace_screen")
            val rightPanel = furnaceJson?.optJSONObject("right_panel")
            if (furnaceJson != null && screen != null) {
                screen.remove("variables")
                rightPanel?.put("$" + "b0ltblade_furnace_flame|default", "textures/gui/newgui/furnace_flame")
                rightPanel?.put("$" + "b0ltblade_furnace_arrow|default", "textures/gui/newgui/furnace_arrow")
                rightPanel?.put("$" + "b0ltblade_furnace_arrow_size|default", JSONArray().put(24).put(16))
                bedrock[furnacePath] = furnaceJson.toString(2).toByteArray(Charsets.UTF_8)
            }
        }

        // The Java progress crops are generated under textures/gui/newgui. The reference
        // UI JSON originally points at fixed textures/ui paths, so remap only those exact
        // progress-image references while leaving unrelated vanilla UI textures untouched.
        val progressTexturePaths = mapOf(
            "textures/ui/packs_java/furnace_flame" to "textures/gui/newgui/furnace_flame",
            "textures/ui/packs_java/furnace_arrow" to "textures/gui/newgui/furnace_arrow",
            "textures/ui/packs_java/brewing_arrow" to "textures/gui/newgui/brewing_arrow",
            "textures/ui/packs_java/brewing_bubbles" to "textures/gui/newgui/brewing_bubbles"
        )

        // The reference brewing UI positions the 12x29 Java bubble sprite at [65, 14].
        // Set that exact offset on the image control itself; do not accumulate pixel
        // corrections or modify a parent layout.
        fun remapProgressTextures(value: Any?): Triple<Boolean, Boolean, Boolean> {
            var changed = false
            var hasBubble = false
            var bubbleOffsetApplied = false
            when (value) {
                is JSONObject -> {
                    var ownsBubbleTexture = false
                    val keys = mutableListOf<String>()
                    val iterator = value.keys()
                    while (iterator.hasNext()) keys += iterator.next()
                    for (key in keys) {
                        val child = value.opt(key)
                        if (child is String) {
                            val replacement = progressTexturePaths[child]
                            if (replacement != null) {
                                value.put(key, replacement)
                                changed = true
                                if (child == "textures/ui/packs_java/brewing_bubbles") {
                                    ownsBubbleTexture = true
                                    hasBubble = true
                                }
                            }
                        } else {
                            val nested = remapProgressTextures(child)
                            changed = changed || nested.first
                            hasBubble = hasBubble || nested.second
                            bubbleOffsetApplied = bubbleOffsetApplied || nested.third
                        }
                    }
                    if (ownsBubbleTexture) {
                        value.put("offset", JSONArray().put(65).put(14))
                        changed = true
                        bubbleOffsetApplied = true
                    }
                }
                is JSONArray -> {
                    for (i in 0 until value.length()) {
                        val child = value.opt(i)
                        if (child is String) {
                            val replacement = progressTexturePaths[child]
                            if (replacement != null) {
                                value.put(i, replacement)
                                changed = true
                                if (child == "textures/ui/packs_java/brewing_bubbles") {
                                    hasBubble = true
                                }
                            }
                        } else {
                            val nested = remapProgressTextures(child)
                            changed = changed || nested.first
                            hasBubble = hasBubble || nested.second
                            bubbleOffsetApplied = bubbleOffsetApplied || nested.third
                        }
                    }
                }
            }
            return Triple(changed, hasBubble, bubbleOffsetApplied)
        }
        for ((uiPath, uiBytes) in bedrock.toMap()) {
            if (!uiPath.startsWith("ui/") || !uiPath.endsWith(".json")) continue
            val uiJson = runCatching { JSONObject(uiBytes.toString(Charsets.UTF_8)) }.getOrNull() ?: continue
            val progressResult = remapProgressTextures(uiJson)
            if (progressResult.first) {
                bedrock[uiPath] = uiJson.toString(2).toByteArray(Charsets.UTF_8)
            }
            if (progressResult.second && !progressResult.third) {
                warnings += "Brewing-bubble texture reference was found in $uiPath, but its own image control has no usable offset array; no parent layout was shifted."
            }
        }
    }

    /** Adds only metadata for Java-derived fallback assets; image pixels are extracted per pack. */
    private fun ensureGenericContainerAssets(bedrock: MutableMap<String, ByteArray>): Int {
        val metadata = mapOf(
            "textures/gui/newgui/fallback_panel.json" to """{"nineslice_size":[7,10,7,7],"base_size":[15,18]}""",
            "textures/gui/newgui/fallback_slot.json" to """{"nineslice_size":2,"base_size":[18,18]}""",
            "textures/gui/newgui/horse_armor_slot.json" to """{"nineslice_size":2,"base_size":[18,18]}""",
            "textures/gui/newgui/fallback_inventory_slot.json" to """{"nineslice_size":2,"base_size":[18,18]}""",
            "textures/gui/newgui/fallback_output_slot.json" to """{"nineslice_size":2,"base_size":[26,26]}""",
            "textures/gui/newgui/creative_panel.json" to """{"nineslice_size":4,"base_size":[9,9]}""",
            "textures/gui/newgui/creative_track.json" to """{"nineslice_size":1,"base_size":[14,112]}""",
            
        )
        var added = 0
        for ((path, jsonText) in metadata) {
            if (path != "textures/gui/newgui/fallback_panel.json" && path !in bedrock) {
                bedrock[path] = jsonText.toByteArray(Charsets.UTF_8)
                added++
            }
        }
        val panelBytes = bedrock["textures/gui/newgui/fallback_panel.png"]
        if (panelBytes != null) {
            val panel = BitmapFactory.decodeByteArray(panelBytes, 0, panelBytes.size)
            if (panel != null) {
                val left = (panel.width - 1) / 2
                val right = left
                val bottom = left
                val top = panel.height - bottom - 1
                val panelMetadata = JSONObject()
                    .put("nineslice_size", JSONArray().put(left).put(top).put(right).put(bottom))
                    .put("base_size", JSONArray().put(panel.width).put(panel.height))
                bedrock["textures/gui/newgui/fallback_panel.json"] =
                    panelMetadata.toString().toByteArray(Charsets.UTF_8)
                panel.recycle()
                added++
            }
        } else if ("textures/gui/newgui/fallback_panel.json" !in bedrock) {
            bedrock["textures/gui/newgui/fallback_panel.json"] =
                metadata.getValue("textures/gui/newgui/fallback_panel.json").toByteArray(Charsets.UTF_8)
            added++
        }
        return added
    }

    /** Combines only the four source-image corners into a 9x9 nine-slice base. */
    private fun createCornerPatch(source: Bitmap, regionWidth: Int, regionHeight: Int): Bitmap? {
        if (regionWidth < 9 || regionHeight < 9 ||
            source.width < regionWidth || source.height < regionHeight) return null
        val output = Bitmap.createBitmap(9, 9, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(output)
        val paint = android.graphics.Paint().apply {
            isAntiAlias = false
            isFilterBitmap = false
            isDither = false
        }
        fun draw(sx: Int, sy: Int, sw: Int, sh: Int, dx: Int, dy: Int) {
            canvas.drawBitmap(
                source,
                android.graphics.Rect(sx, sy, sx + sw, sy + sh),
                android.graphics.Rect(dx, dy, dx + sw, dy + sh),
                paint
            )
        }
        draw(0, 0, 5, 5, 0, 0)
        draw(0, regionHeight - 4, 5, 4, 0, 5)
        draw(regionWidth - 4, 0, 4, 5, 5, 0)
        draw(regionWidth - 4, regionHeight - 4, 4, 4, 5, 5)
        return output
    }

    /** Builds the requested 15x18 fallback panel from Java inventory.png corners and center strips. */
    private fun createFallbackPanel(source: Bitmap, regionWidth: Int, regionHeight: Int): Bitmap? {
        if (regionWidth < 176 || regionHeight < 166 ||
            source.width < regionWidth || source.height < regionHeight) return null

        // Detect the border style from a small corner sample rather than forcing
        // every pack into the same 15x18 nine-slice. The corner's transparency
        // and palette complexity distinguish thin, classic and ornate frames.
        val sampleWidth = minOf(16, source.width)
        val sampleHeight = minOf(18, source.height)
        val sample = IntArray(sampleWidth * sampleHeight)
        source.getPixels(sample, 0, sampleWidth, 0, 0, sampleWidth, sampleHeight)
        val colors = HashSet<Int>()
        var transparentPixels = 0
        for (pixel in sample) {
            colors += pixel
            if (android.graphics.Color.alpha(pixel) == 0) transparentPixels++
        }
        val uniqueColors = colors.size
        val left: Int
        val top: Int
        val bottom: Int
        when {
            transparentPixels >= 200 && uniqueColors <= 3 -> {
                left = 4
                top = 4
                bottom = 4
            }
            transparentPixels >= 200 -> {
                left = 2
                top = 2
                bottom = 2
            }
            transparentPixels < 10 -> {
                left = 4
                top = 4
                bottom = 4
            }
            uniqueColors > 20 -> {
                left = 7
                top = 8
                bottom = 7
            }
            else -> {
                left = 7
                top = 10
                bottom = 7
            }
        }
        val right = left
        val output = Bitmap.createBitmap(left + right + 1, top + bottom + 1, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(output)
        val paint = android.graphics.Paint().apply {
            isAntiAlias = false
            isFilterBitmap = false
            isDither = false
        }
        fun draw(sx: Int, sy: Int, sw: Int, sh: Int, dx: Int, dy: Int) {
            canvas.drawBitmap(
                source,
                android.graphics.Rect(sx, sy, sx + sw, sy + sh),
                android.graphics.Rect(dx, dy, dx + sw, dy + sh),
                paint
            )
        }
        // Extend both upper corner samples down one extra source pixel to form
        // the seam row from the left and right edges, without sampling centerX.
        draw(0, 0, left, top + 1, 0, 0)
        draw(regionWidth - right, 0, right, top + 1, left + 1, 0)
        // Restore the vertical centre-column pieces only. The top strip uses
        // the same height as the extended top corners; the bottom strip uses
        // the bottom-corner height. Both are exactly one source pixel wide.
        val centerX = regionWidth / 2
        draw(centerX, 0, 1, top + 1, left, 0)
        draw(0, regionHeight - bottom, left, bottom, 0, top + 1)
        draw(regionWidth - right, regionHeight - bottom, right, bottom, left + 1, top + 1)
        draw(centerX, regionHeight - bottom, 1, bottom, left, top + 1)
        return output
    }

    private fun hasVisiblePixel(bitmap: Bitmap): Boolean {
        if (bitmap.width <= 0 || bitmap.height <= 0) return false
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels.any { (it ushr 24) != 0 }
    }

    private fun encodePng(bitmap: Bitmap): ByteArray {
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        return output.toByteArray()
    }


    /**
     * Builds Bedrock's legacy gui.png atlas by layering the Java pack's
     * widgets.png over the supplied Bedrock base atlas. The old map/locked
     * decorations in the Java widgets layer at x=0..39, y=106..205 are removed
     * before compositing, leaving the Bedrock base atlas underneath intact.
     */
    private fun convertGuiAtlas(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        guiBasePng: ByteArray?,
        warnings: MutableSet<String>
    ): Int {
        if (guiBasePng == null) {
            warnings += "The Bedrock GUI base atlas was not bundled; widgets.png could not be composited into textures/gui/gui.png."
            return 0
        }
        val widgetBytes = files["${root}assets/minecraft/textures/gui/widgets.png"]
        val base = BitmapFactory.decodeByteArray(guiBasePng, 0, guiBasePng.size)
        if (base == null) {
            warnings += "The bundled gui.png base atlas could not be decoded."
            return 0
        }
        if (widgetBytes == null) {
            bedrock["textures/gui/gui.png"] = guiBasePng
            base.recycle()
            warnings += "The Java pack has no textures/gui/widgets.png; the Bedrock GUI base atlas was copied without a Java overlay."
            return 1
        }
        val widgets = BitmapFactory.decodeByteArray(widgetBytes, 0, widgetBytes.size)
        if (widgets == null) {
            base.recycle()
            warnings += "The Java widgets.png atlas could not be decoded; the Bedrock GUI base atlas was copied without an overlay."
            bedrock["textures/gui/gui.png"] = guiBasePng
            return 1
        }
        if (base.width != widgets.width || base.height != widgets.height) {
            base.recycle()
            widgets.recycle()
            warnings += "The Bedrock GUI base and Java widgets.png dimensions differ; atlas overlay was skipped."
            return 0
        }
        val output = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(output)
        val paint = android.graphics.Paint().apply {
            isAntiAlias = false
            isFilterBitmap = false
            isDither = false
        }
        // Decode returns an immutable bitmap. Make a mutable copy before editing pixels.
        val editableWidgets = widgets.copy(Bitmap.Config.ARGB_8888, true)
        if (editableWidgets == null) {
            base.recycle()
            widgets.recycle()
            output.recycle()
            warnings += "Could not create a mutable widgets.png bitmap; GUI overlay was skipped."
            return 0
        }
        widgets.recycle()
        // Clear only the unwanted Java layer decorations, not the Bedrock base.
        val widgetPixels = IntArray(editableWidgets.width * editableWidgets.height)
        editableWidgets.getPixels(widgetPixels, 0, editableWidgets.width, 0, 0, editableWidgets.width, editableWidgets.height)
        for (y in 106 until minOf(206, editableWidgets.height)) {
            for (x in 0 until minOf(40, editableWidgets.width)) {
                widgetPixels[y * editableWidgets.width + x] = android.graphics.Color.TRANSPARENT
            }
        }
        editableWidgets.setPixels(widgetPixels, 0, editableWidgets.width, 0, 0, editableWidgets.width, editableWidgets.height)
        canvas.drawBitmap(editableWidgets, 0f, 0f, paint)
        // The bundled gui.png is the final foreground layer and must sit above widgets.png.
        canvas.drawBitmap(base, 0f, 0f, paint)
        val bytes = ByteArrayOutputStream()
        output.compress(Bitmap.CompressFormat.PNG, 100, bytes)
        bedrock["textures/gui/gui.png"] = bytes.toByteArray()
        base.recycle()
        editableWidgets.recycle()
        output.recycle()
        return 1
    }

    /**
     * Maps Java wearable armor layer textures to Bedrock's required names.
     * Java uses e.g. diamond_layer_1.png; Bedrock expects diamond_1.png.
     * Leather's base and overlay layers are composited because Bedrock uses
     * one tinted leather texture per layer.
     */
    private fun convertArmor(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        val armorPrefix = "${root}assets/minecraft/textures/models/armor/"
        val mappings = mapOf(
            "chainmail_layer_1.png" to "chain_1.png",
            "chainmail_layer_2.png" to "chain_2.png",
            "diamond_layer_1.png" to "diamond_1.png",
            "diamond_layer_2.png" to "diamond_2.png",
            "gold_layer_1.png" to "gold_1.png",
            "gold_layer_2.png" to "gold_2.png",
            "iron_layer_1.png" to "iron_1.png",
            "iron_layer_2.png" to "iron_2.png",
            "netherite_layer_1.png" to "netherite_1.png",
            "netherite_layer_2.png" to "netherite_2.png",
            "turtle_layer_1.png" to "turtle_1.png",
            "turtle_layer_2.png" to "turtle_2.png",
            // Bake the original Java overlay over the converted base below.
            "leather_layer_1.png" to "leather_1.png",
            "leather_layer_2.png" to "leather_2.png"
        )
        var copied = 0
        for ((sourceName, targetName) in mappings) {
            val bytes = files[armorPrefix + sourceName] ?: continue
            if (bedrock.putIfAbsent("textures/models/armor/$targetName", bytes) == null) copied++
            else warnings += "Armor texture collision at $targetName; the first file was kept."
        }

        // Worn leather armor: composite the untouched Java overlay on top of
        // the base texture, then keep the combined image at leather_1/2.png.
        // The overlay file itself is not recolored, whitened or alpha-modified.
        for (layer in 1..2) {
            val baseKey = "textures/models/armor/leather_$layer.png"
            val overlaySource = files[armorPrefix + "leather_layer_" + layer + "_overlay.png"] ?: continue
            val baseBytes = bedrock[baseKey] ?: continue
            val base = BitmapFactory.decodeByteArray(baseBytes, 0, baseBytes.size)
            val overlay = BitmapFactory.decodeByteArray(overlaySource, 0, overlaySource.size)
            if (base == null || overlay == null) {
                base?.recycle()
                overlay?.recycle()
                warnings += "Leather armor layer $layer could not be decoded; its base texture was retained."
                continue
            }
            try {
                if (base.width != overlay.width || base.height != overlay.height) {
                    warnings += "Leather armor layer $layer base/overlay dimensions did not match; the base texture was retained."
                    continue
                }
                val combined = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(combined)
                canvas.drawBitmap(base, 0f, 0f, android.graphics.Paint().apply {
                    isFilterBitmap = false
                    isAntiAlias = false
                    isDither = false
                })
                canvas.drawBitmap(overlay, 0f, 0f, android.graphics.Paint().apply {
                    isFilterBitmap = false
                    isAntiAlias = false
                    isDither = false
                })
                bedrock[baseKey] = encodePng(combined)
                combined.recycle()
            } finally {
                base.recycle()
                overlay.recycle()
            }
        }

        // Leather inventory icons use a different Bedrock representation from
        // worn armor: merge the Java base icon with its overlay into a TGA.
        // Overlay pixels are retained as RGB with alpha=3, matching the
        // reference porter's tint-mask output; base pixels remain unchanged.
        val itemPrefix = "${root}assets/minecraft/textures/items/"
        for (part in listOf("helmet", "chestplate", "leggings", "boots")) {
            val baseName = "leather_${part}.png"
            val overlayName = "leather_${part}_overlay.png"
            val baseBytes = files[itemPrefix + baseName]
            val overlayBytes = files[itemPrefix + overlayName]
            if (baseBytes == null || overlayBytes == null) continue

            val base = BitmapFactory.decodeByteArray(baseBytes, 0, baseBytes.size)
            val overlay = BitmapFactory.decodeByteArray(overlayBytes, 0, overlayBytes.size)
            if (base == null || overlay == null) {
                base?.recycle()
                overlay?.recycle()
                warnings += "Leather $part item texture could not be decoded; original PNG assets were retained."
                continue
            }
            try {
                if (base.width != overlay.width || base.height != overlay.height) {
                    warnings += "Leather $part item base/overlay dimensions did not match; original PNG assets were retained."
                    continue
                }
                val basePixels = IntArray(base.width * base.height)
                val overlayPixels = IntArray(overlay.width * overlay.height)
                base.getPixels(basePixels, 0, base.width, 0, 0, base.width, base.height)
                overlay.getPixels(overlayPixels, 0, overlay.width, 0, 0, overlay.width, overlay.height)
                val hasOverlay = overlayPixels.any { (it ushr 24) != 0 }
                if (!hasOverlay) {
                    // The reference pack leaves a fully transparent overlay pair
                    // as PNGs (e.g. its leather chestplate overlay).
                    continue
                }
                for (i in basePixels.indices) {
                    val overlayPixel = overlayPixels[i]
                    if ((overlayPixel ushr 24) != 0) {
                        basePixels[i] = (3 shl 24) or (overlayPixel and 0x00ffffff)
                    }
                }
                val merged = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
                merged.setPixels(basePixels, 0, base.width, 0, 0, base.width, base.height)
                val target = "textures/items/leather_${part}.tga"
                if (bedrock.putIfAbsent(target, encodeTga32(merged)) == null) copied++
                merged.recycle()
                // The TGA replaces the two source PNG layers, as in the
                // reference output. Keep the PNG pair only for empty overlays.
                bedrock.remove("textures/items/$baseName")
                bedrock.remove("textures/items/$overlayName")
            } finally {
                base.recycle()
                overlay.recycle()
            }
        }
        return copied
    }

    /** Writes an uncompressed 32-bit top-left-origin TGA with BGRA pixels. */
    private fun encodeTga32(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        require(width in 1..65535 && height in 1..65535) { "Armor texture dimensions are invalid." }
        val out = ByteArrayOutputStream(18 + width * height * 4)
        out.write(0) // ID length
        out.write(0) // no color map
        out.write(2) // uncompressed true-color image
        repeat(5) { out.write(0) } // color-map specification
        out.write(0); out.write(0) // x origin
        out.write(0); out.write(0) // y origin
        out.write(width and 0xff); out.write((width shr 8) and 0xff)
        out.write(height and 0xff); out.write((height shr 8) and 0xff)
        out.write(32) // bits per pixel
        out.write(0x28) // 8 alpha bits, top-left origin
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        for (pixel in pixels) {
            out.write(pixel and 0xff)          // B
            out.write((pixel shr 8) and 0xff)   // G
            out.write((pixel shr 16) and 0xff)  // R
            out.write((pixel ushr 24) and 0xff) // A
        }
        return out.toByteArray()
    }

    /**
     * Maps Java font atlases into Bedrock's separate font directory.
     * The ASCII atlas is named default8.png by Bedrock.
     */
    /**
     * Swim Pack Porter sampled the bottom-right pixel of every texture in
     * textures/items and made every exact match fully transparent. This keeps
     * that color-key behavior but fixes its swapped x/y lookup and only applies
     * it when an opaque corner color is repeated enough to plausibly be a
     * deliberate flat background. Existing transparent pixels are untouched.
     */
    private fun removeItemCornerColor(bedrock: MutableMap<String, ByteArray>): Int {
        var cleaned = 0
        for ((path, bytes) in bedrock.toMap()) {
            if (!path.startsWith("textures/items/") || !path.endsWith(".png", true)) continue
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
            if (bitmap.width < 2 || bitmap.height < 2) {
                bitmap.recycle()
                continue
            }
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val key = pixels[pixels.lastIndex]
            val alpha = (key ushr 24) and 0xff
            if (alpha < 250) {
                bitmap.recycle()
                continue
            }
            val matches = pixels.count { it == key }
            val minimumMatches = maxOf(4, pixels.size / 100)
            if (matches < minimumMatches) {
                bitmap.recycle()
                continue
            }
            var changed = false
            for (i in pixels.indices) {
                if (pixels[i] == key) {
                    pixels[i] = 0x00ffffff
                    changed = true
                }
            }
            if (changed) {
                bitmap.setPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                bedrock[path] = encodePng(bitmap)
                cleaned++
            }
            bitmap.recycle()
        }
        return cleaned
    }

    /** Extracts the 19 effect icons from the lower inventory-texture strip. */
    private fun convertPotionEffectIcons(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        val path = root + "assets/minecraft/textures/gui/container/inventory.png"
        val bytes = files[path] ?: return 0
        val sheet = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (sheet == null) {
            warnings += "The Java inventory texture could not be decoded; potion-effect icons were skipped."
            return 0
        }
        val cell = Math.round(sheet.height / 14.2222222222).toInt()
        val startY = sheet.height - Math.round(sheet.height / 4.41379310345).toInt()
        val names = listOf(
            "speed_effect.png", "slowness_effect.png", "haste_effect.png",
            "mining_fatigue_effect.png", "strength_effect.png", "weakness_effect.png",
            "poison_effect.png", "regeneration_effect.png", "invisibility_effect.png",
            "saturation_effect.png", "jump_boost_effect.png", "nausea_effect.png",
            "night_vision_effect.png", "blindness_effect.png", "resistance_effect.png",
            "fire_resistance_effect.png", "water_breathing_effect.png", "wither_effect.png",
            "absorption_effect.png"
        )
        if (cell <= 0 || startY < 0 || startY + 3 * cell > sheet.height || 8 * cell > sheet.width) {
            sheet.recycle()
            warnings += "The Java inventory texture dimensions do not contain the expected potion-effect icon strip; extraction was skipped."
            return 0
        }
        var copied = 0
        // Java 1.8.9 inventory.png stores the status-effect tray above the effect-icon strip.
        // Bedrock uses textures/ui/effect_background.png (120x32 logical pixels).
        val inventoryScale = Math.round(sheet.width / 256.0).toInt()
        val effectPanelWidth = 120 * inventoryScale
        val effectPanelHeight = 32 * inventoryScale
        val effectPanelY = 166 * inventoryScale
        if (inventoryScale > 0 && sheet.width >= effectPanelWidth && sheet.height >= effectPanelY + effectPanelHeight) {
            val panel = Bitmap.createBitmap(sheet, 0, effectPanelY, effectPanelWidth, effectPanelHeight)
            bedrock["textures/ui/effect_background.png"] = encodePng(panel)
            panel.recycle()
            copied++
        } else {
            warnings += "The Java inventory texture did not contain the expected status-effect background region; effect_background.png was skipped."
        }
        for (i in names.indices) {
            val x = (i % 8) * cell
            val y = startY + (i / 8) * cell
            val icon = Bitmap.createBitmap(sheet, x, y, cell, cell)
            val target = "textures/ui/" + names[i]
            if (bedrock.putIfAbsent(target, encodePng(icon)) == null) copied++
            icon.recycle()
        }
        sheet.recycle()
        return copied
    }

    /**
     * Ports the Java XP bar and crosshair crops from textures/gui/icons.png.
     * The source porter writes XP bars at 728x20 and registers nine-slice JSON.
     */
    /** Extract the Java crosshair independently from the XP HUD assets. */
    private fun convertXpAndCrosshair(files: Map<String, ByteArray>, root: String, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>): Int {
        val bytes = files[root + "assets/minecraft/textures/gui/icons.png"] ?: return 0
        val icons = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (icons == null) { warnings += "The Java icons.png texture could not be decoded; crosshair extraction was skipped."; return 0 }
        val crosshairSize = icons.width / 16
        var written = 0
        if (crosshairSize > 0 && icons.height >= crosshairSize) {
            val crop = Bitmap.createBitmap(icons, 0, 0, crosshairSize, crosshairSize)
            val output = Bitmap.createBitmap(crosshairSize, crosshairSize, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(output)
            canvas.drawColor(android.graphics.Color.BLACK)
            canvas.drawBitmap(crop, 0f, 0f, null)
            bedrock["textures/ui/cross_hair.png"] = encodePng(output)
            crop.recycle(); output.recycle(); written++
        } else warnings += "The Java icons.png dimensions are too small for crosshair extraction."
        icons.recycle()
        return written
    }

    /** Emit the XP/progress textures and the exact fixed JSON sidecars supplied for UI and achievements. */
    private fun convertExperienceBarAssets(files: Map<String, ByteArray>, root: String, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>): Int {
        val bytes = files[root + "assets/minecraft/textures/gui/icons.png"]
        if (bytes == null) { warnings += "The Java icons.png texture was not found; XP assets were not generated."; return 0 }
        val icons = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (icons == null) { warnings += "The Java icons.png texture could not be decoded; XP assets were not generated."; return 0 }
        val barY = icons.height / 4
        val barWidth = icons.width - Math.round(icons.width / 3.45945945946).toInt()
        val barHeight = Math.round(5.0 * icons.width / 256.0).toInt()
        if (barWidth <= 0 || barHeight <= 0 || barY < 0 || barY + barHeight * 2 > icons.height) {
            icons.recycle(); warnings += "The Java icons.png dimensions do not contain the expected XP bar rows; XP assets were skipped."; return 0
        }
        val emptyCrop = Bitmap.createBitmap(icons, 0, barY, barWidth, barHeight)
        val fullCrop = Bitmap.createBitmap(icons, 0, barY + barHeight, barWidth, barHeight)
        icons.recycle()
        val emptyPng = encodePng(emptyCrop); val fullPng = encodePng(fullCrop)
        emptyCrop.recycle(); fullCrop.recycle()
        val sidecar = """{
  "base_size": [
    182,
    5
  ],
  "nineslice_size": [
    1,
    0,
    1,
    0
  ]
}""".toByteArray(Charsets.UTF_8)
        val emptyNames = listOf("empty_progress_bar", "experience_bar_empty_blue", "experiencebarempty")
        val fullNames = listOf("experience_bar_full_blue", "experiencebarfull", "filled_progress_bar")
        var written = 0
        for (name in emptyNames) { bedrock["textures/ui/$name.png"] = emptyPng; bedrock["textures/ui/$name.json"] = sidecar; written += 2 }
        for (name in fullNames) { bedrock["textures/ui/$name.png"] = fullPng; bedrock["textures/ui/$name.json"] = sidecar; written += 2 }
        bedrock["textures/gui/achievements/hotdogempty.png"] = emptyPng
        bedrock["textures/gui/achievements/hotdogempty.json"] = sidecar
        bedrock["textures/gui/achievements/hotdogfull.png"] = fullPng
        bedrock["textures/gui/achievements/hotdogfull.json"] = sidecar
        // Exact transparent 1x5 nub.png from the supplied achievements archive.
        bedrock["textures/gui/achievements/nub.png"] = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAAFCAYAAACEhIafAAAAJklEQVR4nAAZAOb/AgAAAAACAAAAAAIAAAAAAgAAAAACAAAAAAMAAK8ACyCpIcMAAAAASUVORK5CYII=")
        written += 5
        // The gameplay HUD tiles this separate 11x5 texture over the XP bar.
        val nub = Bitmap.createBitmap(11, 5, Bitmap.Config.ARGB_8888)
        bedrock["textures/ui/experiencenub.png"] = encodePng(nub); nub.recycle(); written++
        if (barWidth != 182 || barHeight != 5) warnings += "The extracted Java XP bar is ${barWidth}x${barHeight}; the supplied JSON descriptors expect 182x5."
        return written
    }

    /**
     * Builds Bedrock's pre-tinted drinkable, splash and lingering potion textures.
     * The base bottle texture is also filled with the vanilla no-effect potion
     * colour so water/mundane/thick/awkward bottles are not rendered empty.
     */
    private fun generatePotionVariants(
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        val overlay = bedrock["textures/items/potion_overlay.png"]
        val variants = listOf(
            "blindness" to intArrayOf(128, 128, 128),
            "damageBoost" to intArrayOf(255, 0, 0),
            "fireResistance" to intArrayOf(255, 200, 0),
            "harm" to intArrayOf(255, 0, 0),
            "heal" to intArrayOf(255, 0, 0),
            "invisibility" to intArrayOf(128, 128, 128),
            "jump" to intArrayOf(0, 255, 0),
            "luck" to intArrayOf(0, 255, 0),
            "moveSlowdown" to intArrayOf(0, 255, 255),
            "moveSpeed" to intArrayOf(0, 255, 255),
            "nightVision" to intArrayOf(0, 0, 255),
            "poison" to intArrayOf(0, 255, 0),
            "regeneration" to intArrayOf(255, 175, 175),
            "slowFall" to intArrayOf(192, 192, 192),
            "turtleMaster" to intArrayOf(192, 192, 192),
            "waterBreathing" to intArrayOf(0, 0, 255),
            "weakness" to intArrayOf(192, 192, 192),
            "wither" to intArrayOf(0, 0, 0),
            // Additional Bedrock potion effect texture identifiers.
            "digSpeed" to intArrayOf(217, 192, 67),
            "digSlowdown" to intArrayOf(74, 66, 23),
            "confusion" to intArrayOf(85, 29, 74),
            "resistance" to intArrayOf(153, 69, 58),
            "hunger" to intArrayOf(88, 118, 83),
            "healthBoost" to intArrayOf(248, 125, 35),
            "absorption" to intArrayOf(37, 82, 165),
            "saturation" to intArrayOf(248, 36, 35),
            "levitation" to intArrayOf(206, 255, 255),
            "windCharged" to intArrayOf(184, 217, 231),
            "weaving" to intArrayOf(217, 217, 217),
            "oozing" to intArrayOf(132, 184, 40),
            "infested" to intArrayOf(126, 155, 104),
            "freezing" to intArrayOf(127, 203, 255)
        )

        val families = listOf(
            "textures/items/potion_bottle_drinkable.png" to "potion_bottle_",
            "textures/items/potion_bottle_splash.png" to "potion_bottle_splash_",
            "textures/items/potion_bottle_lingering.png" to "potion_bottle_lingering_"
        )
        val available = families.filter { bedrock.containsKey(it.first) }
        if (available.isEmpty()) {
            if (overlay != null || bedrock.keys.any { it.contains("potion_bottle_") }) {
                warnings += "Potion textures were found without a supported drinkable, splash or lingering base bottle; potion variants were skipped."
            }
            return 0
        }
        if (overlay == null) {
            warnings += "Potion bottle bases were found, but textures/items/potion_overlay.png is missing; liquid fills and potion variants were skipped."
            return 0
        }

        var generated = 0
        val noEffectWaterColor = intArrayOf(56, 93, 198) // Vanilla no-effect potion colour (#385DC6).
        for ((basePath, prefix) in available) {
            val originalBase = bedrock[basePath] ?: continue
            val waterFilled = createPotionWaterBase(originalBase, overlay, noEffectWaterColor, warnings)
            if (waterFilled != null) {
                bedrock[basePath] = waterFilled
                generated++
            }
            // Effect bottles are composited from the original empty glass base,
            // not the blue no-effect base, so the water tint cannot leak into them.
            generated += generatePotionFamily(
                bedrock, originalBase, overlay, prefix, variants, warnings
            )
        }
        return generated
    }

    /**
     * Applies the vanilla no-effect blue liquid to a bottle base while preserving
     * the source glass, highlights and alpha. Used for water, mundane, thick and
     * awkward potion appearances, which intentionally share one texture.
     */
    private fun createPotionWaterBase(
        baseBytes: ByteArray,
        overlayBytes: ByteArray,
        tint: IntArray,
        warnings: MutableSet<String>
    ): ByteArray? {
        val base = BitmapFactory.decodeByteArray(baseBytes, 0, baseBytes.size)
        val overlay = BitmapFactory.decodeByteArray(overlayBytes, 0, overlayBytes.size)
        if (base == null || overlay == null) {
            base?.recycle()
            overlay?.recycle()
            warnings += "A potion bottle or overlay texture could not be decoded; its no-effect liquid fill was skipped."
            return null
        }
        val scaled = if (overlay.width != base.width || overlay.height != base.height) {
            Bitmap.createScaledBitmap(overlay, base.width, base.height, false)
        } else overlay
        val pixels = IntArray(base.width * base.height)
        scaled.getPixels(pixels, 0, base.width, 0, 0, base.width, base.height)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            val alpha = (pixel ushr 24) and 0xff
            if (alpha == 0) continue
            val red = (((pixel ushr 16) and 0xff) * tint[0] / 255)
            val green = (((pixel ushr 8) and 0xff) * tint[1] / 255)
            val blue = ((pixel and 0xff) * tint[2] / 255)
            pixels[i] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
        }
        val liquid = Bitmap.createBitmap(pixels, base.width, base.height, Bitmap.Config.ARGB_8888)
        val output = base.copy(Bitmap.Config.ARGB_8888, true)
        android.graphics.Canvas(output).drawBitmap(liquid, 0f, 0f, null)
        val result = encodePng(output)
        output.recycle()
        liquid.recycle()
        if (scaled !== overlay) scaled.recycle()
        base.recycle()
        overlay.recycle()
        return result
    }

    private fun generatePotionFamily(
        bedrock: MutableMap<String, ByteArray>,
        baseBytes: ByteArray,
        overlayBytes: ByteArray,
        prefix: String,
        variants: List<Pair<String, IntArray>>,
        warnings: MutableSet<String>
    ): Int {
        val base = BitmapFactory.decodeByteArray(baseBytes, 0, baseBytes.size)
        val overlay = BitmapFactory.decodeByteArray(overlayBytes, 0, overlayBytes.size)
        if (base == null || overlay == null) {
            base?.recycle()
            overlay?.recycle()
            warnings += "A potion bottle or overlay texture could not be decoded; that potion family was skipped."
            return 0
        }
        val scaledOverlay = if (overlay.width != base.width || overlay.height != base.height) {
            Bitmap.createScaledBitmap(overlay, base.width, base.height, true)
        } else overlay
        val overlayPixels = IntArray(base.width * base.height)
        scaledOverlay.getPixels(overlayPixels, 0, base.width, 0, 0, base.width, base.height)
        var generated = 0
        for ((name, tint) in variants) {
            val tintedPixels = IntArray(overlayPixels.size)
            for (i in overlayPixels.indices) {
                val pixel = overlayPixels[i]
                val alpha = (pixel ushr 24) and 0xff
                val red = (((pixel ushr 16) and 0xff) + tint[0]) / 2
                val green = (((pixel ushr 8) and 0xff) + tint[1]) / 2
                val blue = ((pixel and 0xff) + tint[2]) / 2
                tintedPixels[i] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
            }
            val tinted = Bitmap.createBitmap(tintedPixels, base.width, base.height, Bitmap.Config.ARGB_8888)
            val output = base.copy(Bitmap.Config.ARGB_8888, true)
            android.graphics.Canvas(output).drawBitmap(tinted, 0f, 0f, null)
            val target = "textures/items/" + prefix + name + ".png"
            if (bedrock.putIfAbsent(target, encodePng(output)) == null) generated++
            output.recycle()
            tinted.recycle()
        }
        if (scaledOverlay !== overlay) scaledOverlay.recycle()
        base.recycle()
        overlay.recycle()
        return generated
    }

    private fun convertFonts(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        var copied = 0
        val prefixes = listOf(
            "${root}assets/minecraft/textures/font/",
            "${root}assets/minecraft/font/",
            "${root}assets/minecraft/mcpatcher/font/"
        )
        for ((path, bytes) in files) {
            val prefix = prefixes.firstOrNull { path.startsWith(it) } ?: continue
            val relative = path.removePrefix(prefix)
            if (relative.startsWith("._") || relative.endsWith(".DS_Store")) continue
            if (!relative.endsWith(".png", true)) {
                warnings += "Non-PNG font asset '$relative' was not copied; font definitions need separate compatibility handling."
                continue
            }
            val targetName = if (relative.equals("ascii.png", true)) "default8.png" else relative
            val target = "font/$targetName"
            if (bedrock.putIfAbsent(target, bytes) == null) copied++
            else warnings += "Font path collision at $target; the first file was kept."
        }
        return copied
    }

    /**
     * Copies non-animated miscellaneous assets that have reasonably direct
     * Bedrock counterparts: MCPatcher colormaps, title panoramas and sounds.
     * Sky .properties and cube-map generation are deliberately left for a
     * dedicated image/configuration implementation rather than guessed.
     */
    private fun convertMiscAssets(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        var copied = 0
        val mappings = listOf(
            "${root}assets/minecraft/mcpatcher/colormap/" to "textures/colormap/",
            "${root}assets/minecraft/textures/gui/title/background/" to "textures/ui/"
        )
        for ((path, bytes) in files) {
            if (path.startsWith("${root}assets/minecraft/textures/blocks/destroy_stage_")) continue
            val mapping = mappings.firstOrNull { path.startsWith(it.first) }
            if (mapping != null) {
                val relative = path.removePrefix(mapping.first)
                if (relative.startsWith("._") || relative.endsWith(".DS_Store")) continue
                val target = mapping.second + relative
                if (bedrock.putIfAbsent(target, bytes) == null) copied++
                continue
            }
            val soundPrefix = "${root}assets/minecraft/sounds/"
            if (path.startsWith(soundPrefix) && !path.endsWith(".ogg", true) &&
                !path.endsWith("sounds.json", true)) {
                warnings += "Non-OGG sound asset '${path.removePrefix(soundPrefix)}' was not copied; Bedrock resource-pack audio uses OGG."
            }
        }

        return copied
    }

    /**
     * Rebuilds the six legacy Java bed faces into Bedrock's 64x64-style bed UV
     * atlas, then generates the sixteen Bedrock dye variants from the same
     * pack artwork. Existing modern Java entity-bed textures take precedence.
     */
    private fun convertBedTextures(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        val entityBedPrefix = "${root}assets/minecraft/textures/entity/bed/"
        if (files.keys.any { it.startsWith(entityBedPrefix) && it.endsWith(".png", true) }) return 0

        val names = listOf(
            "bed_head_top", "bed_head_side", "bed_head_end",
            "bed_feet_top", "bed_feet_side", "bed_feet_end"
        )
        val decoded = linkedMapOf<String, Bitmap>()
        for (name in names) {
            val candidates = listOf(
                "${root}assets/minecraft/textures/blocks/$name.png",
                "${root}assets/minecraft/textures/block/$name.png"
            )
            val path = candidates.firstOrNull(files::containsKey) ?: run {
                decoded.values.forEach(Bitmap::recycle)
                if (names.any { n ->
                    files.containsKey("${root}assets/minecraft/textures/blocks/$n.png") ||
                        files.containsKey("${root}assets/minecraft/textures/block/$n.png")
                }) warnings += "Legacy bed conversion needs all six Java bed face textures; '$name.png' is missing."
                return 0
            }
            val bytes = files[path] ?: continue
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bitmap == null) {
                decoded.values.forEach(Bitmap::recycle)
                warnings += "Could not decode Java bed face '$name.png'; Bedrock bed textures were skipped."
                return 0
            }
            decoded[name] = bitmap
        }

        val headTop = decoded.getValue("bed_head_top")
        val faceSize = headTop.width
        val allValid = faceSize > 0 && faceSize == headTop.height && faceSize <= 512 &&
            decoded.values.all { it.width == faceSize && it.height == faceSize }
        if (!allValid) {
            decoded.values.forEach(Bitmap::recycle)
            warnings += "Java bed face textures must all be equal square images up to 512x512; Bedrock bed conversion was skipped."
            return 0
        }

        val bedAtlas = assembleBedAtlas(decoded, bedrock["textures/blocks/planks_oak.png"])
        decoded.values.forEach(Bitmap::recycle)
        if (bedAtlas == null) {
            warnings += "Could not assemble the Java bed faces into Bedrock's bed texture layout."
            return 0
        }

        val atlasBytes = encodePng(bedAtlas)
        bedrock["textures/entity/bed/red.png"] = atlasBytes
        val colors = linkedMapOf(
            "black" to intArrayOf(20, 20, 20),
            "blue" to intArrayOf(20, 20, 255),
            "brown" to intArrayOf(120, 75, 40),
            "cyan" to intArrayOf(20, 165, 165),
            "gray" to intArrayOf(120, 120, 120),
            "green" to intArrayOf(100, 200, 20),
            "light_blue" to intArrayOf(40, 150, 220),
            "lime" to intArrayOf(120, 255, 25),
            "magenta" to intArrayOf(190, 60, 180),
            "orange" to intArrayOf(255, 127, 25),
            "pink" to intArrayOf(245, 140, 170),
            "purple" to intArrayOf(130, 45, 180),
            "silver" to intArrayOf(180, 180, 180),
            "white" to intArrayOf(240, 240, 240),
            "yellow" to intArrayOf(255, 190, 25)
        )
        val baseDraw = kotlin.math.round(bedAtlas.width / 10.6666666667).toInt()
        val firstRegion = android.graphics.Rect(
            bedAtlas.width / 32,
            baseDraw + bedAtlas.height / 8,
            bedAtlas.width / 32 + bedAtlas.width / 4 + bedAtlas.width / 8,
            baseDraw + bedAtlas.height / 8 + bedAtlas.width / 4 + bedAtlas.width / 8
        )
        val secondRegion = android.graphics.Rect(
            baseDraw + bedAtlas.width / 4,
            bedAtlas.width / 32,
            baseDraw + bedAtlas.width / 2,
            bedAtlas.width / 32 + baseDraw - bedAtlas.width / 32
        )
        for ((name, tint) in colors) {
            val variant = bedAtlas.copy(Bitmap.Config.ARGB_8888, true)
            tintBedRegion(bedAtlas, variant, firstRegion, tint)
            tintBedRegion(bedAtlas, variant, secondRegion, tint)
            bedrock["textures/entity/bed/$name.png"] = encodePng(variant)
            variant.recycle()
        }
        bedAtlas.recycle()
        return colors.size + 1
    }

    private fun assembleBedAtlas(faces: Map<String, Bitmap>, planksBytes: ByteArray?): Bitmap? {
        val headTop = faces.getValue("bed_head_top")
        val headSide = faces.getValue("bed_head_side")
        val headEnd = faces.getValue("bed_head_end")
        val feetTop = faces.getValue("bed_feet_top")
        val feetSide = faces.getValue("bed_feet_side")
        val feetEnd = faces.getValue("bed_feet_end")
        val faceSize = headTop.width
        val outputSize = faceSize * 4
        val baseDraw = kotlin.math.round(outputSize / 10.6666666667).toInt()
        val feetHeight = kotlin.math.round(feetSide.height / 5.33333333333).toInt().coerceAtLeast(1)
        val feetStart = (0 until feetSide.height).firstOrNull { y ->
            (0 until feetSide.width).any { x -> android.graphics.Color.alpha(feetSide.getPixel(x, y)) > 0 }
        } ?: 0
        val output = Bitmap.createBitmap(outputSize, outputSize, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(output)
        val paint = android.graphics.Paint().apply {
            isAntiAlias = false
            isFilterBitmap = false
            isDither = false
        }

        fun drawFace(source: Bitmap, x: Int, y: Int, rotation: Int = 0, flipH: Boolean = false, flipV: Boolean = false, sourceOffsetX: Int = 0) {
            val transformed = transformBedFace(source, rotation, flipH, flipV)
            canvas.save()
            canvas.clipRect(x.toFloat(), y.toFloat(), (x + source.width).toFloat(), (y + source.height).toFloat())
            canvas.drawBitmap(transformed, (x - sourceOffsetX).toFloat(), y.toFloat(), paint)
            canvas.restore()
            transformed.recycle()
        }

        drawFace(headTop, baseDraw, baseDraw, rotation = 90)
        drawFace(feetTop, baseDraw, baseDraw + faceSize, rotation = 90)
        drawFace(headSide, baseDraw + headSide.width, baseDraw, rotation = 90, sourceOffsetX = feetStart)
        drawFace(headSide, -feetHeight, baseDraw, rotation = 90, flipH = true)
        drawFace(feetSide, baseDraw + feetSide.width, baseDraw + feetTop.height, rotation = 90, sourceOffsetX = feetStart)
        drawFace(feetSide, -feetHeight, baseDraw + feetTop.height, rotation = 90, flipH = true)
        drawFace(feetEnd, baseDraw + feetEnd.width, -feetHeight, rotation = 180)
        drawFace(headEnd, baseDraw, -feetHeight, rotation = 180)

        if (planksBytes != null) {
            val planks = BitmapFactory.decodeByteArray(planksBytes, 0, planksBytes.size)
            if (planks != null) {
                val scaled = Bitmap.createScaledBitmap(planks, faceSize, faceSize, false)
                val plankX = baseDraw + feetSide.width * 2 - feetStart - feetHeight
                canvas.drawBitmap(scaled, plankX.toFloat(), baseDraw.toFloat(), paint)
                canvas.drawBitmap(scaled, plankX.toFloat(), (baseDraw + feetTop.width).toFloat(), paint)
                if (scaled !== planks) scaled.recycle()
                planks.recycle()
            }
        }

        fun cropBottom(source: Bitmap, fromRight: Boolean): Bitmap {
            val left = if (fromRight) source.width - feetHeight else 0
            return Bitmap.createBitmap(source, left, source.height - feetHeight, feetHeight, feetHeight)
        }
        fun drawFoot(source: Bitmap, xCell: Int, yCell: Int) {
            canvas.drawBitmap(source, (feetHeight * xCell).toFloat(),
                (baseDraw + headTop.width * 2 + feetHeight * yCell).toFloat(), paint)
        }

        val endFoot0 = cropBottom(feetEnd, false)
        val endFoot1 = cropBottom(feetEnd, true)
        val sideEndFoot = cropBottom(feetSide, false)
        val headFoot0 = cropBottom(headEnd, false)
        val headFoot1 = cropBottom(headEnd, true)
        val sideHeadFoot = cropBottom(headEnd, true)

        val endFoot0Flip = transformBedFace(endFoot0, 0, flipV = true)
        val endFoot1Flip = transformBedFace(endFoot1, 0, flipV = true)
        val headFoot0Flip = transformBedFace(headFoot0, 0, flipV = true)
        val headFoot1Flip = transformBedFace(headFoot1, 0, flipV = true)
        val sideEnd90 = transformBedFace(sideEndFoot, 90)
        val sideEnd270 = transformBedFace(sideEndFoot, 270)
        val sideHead90 = transformBedFace(sideHeadFoot, 90)
        val sideHead270 = transformBedFace(sideHeadFoot, 270)

        drawFoot(endFoot0Flip, 2, 2)
        val endFoot0FlipH = transformBedFace(endFoot0Flip, 0, flipH = true)
        drawFoot(endFoot0FlipH, 1, 2)
        drawFoot(endFoot1Flip, 6, 2)
        val endFoot1FlipH = transformBedFace(endFoot1Flip, 0, flipH = true)
        drawFoot(endFoot1FlipH, 5, 2)
        drawFoot(sideEnd270, 0, 3)
        drawFoot(sideEnd270, 4, 3)
        drawFoot(sideEnd90, 2, 3)
        drawFoot(sideEnd90, 6, 3)
        drawFoot(sideHead270, 0, 1)
        drawFoot(sideHead90, 2, 1)
        drawFoot(sideHead270, 4, 1)
        drawFoot(sideHead90, 6, 1)
        val headFoot0FlipH = transformBedFace(headFoot0Flip, 0, flipH = true)
        drawFoot(headFoot0FlipH, 5, 0)
        drawFoot(endFoot0Flip, 6, 0)
        val headFoot1FlipH = transformBedFace(headFoot1Flip, 0, flipH = true)
        drawFoot(headFoot1FlipH, 1, 0)
        drawFoot(endFoot1Flip, 2, 0)
        drawFoot(endFoot0, 3, 3)
        drawFoot(endFoot1, 7, 3)
        drawFoot(headFoot0, 7, 1)
        drawFoot(headFoot1, 3, 1)

        listOf(endFoot0, endFoot1, sideEndFoot, headFoot0, headFoot1, sideHeadFoot,
            endFoot0Flip, endFoot1Flip, headFoot0Flip, headFoot1Flip, sideEnd90, sideEnd270,
            sideHead90, sideHead270, endFoot0FlipH, endFoot1FlipH, headFoot0FlipH, headFoot1FlipH
        ).forEach(Bitmap::recycle)
        return output
    }

    /**
     * Pixel-exact port of Swim Porter's transform sequence.
     *
     * Swim uses imaging.Rotate90/180/270 (counter-clockwise), then applies
     * FlipH/FlipV to the rotated result. Android Canvas positive rotations
     * use a different coordinate convention, so doing this with a Canvas
     * matrix was easy to get subtly backwards. Explicit source-coordinate
     * mapping keeps the order and direction identical to Swim.
     */
    private fun transformBedFace(
        source: Bitmap,
        rotation: Int,
        flipH: Boolean = false,
        flipV: Boolean = false
    ): Bitmap {
        val normalizedRotation = ((rotation % 360) + 360) % 360
        require(normalizedRotation == 0 || normalizedRotation == 90 ||
            normalizedRotation == 180 || normalizedRotation == 270) {
            "Unsupported bed-face rotation: $rotation"
        }

        // The bed face crops are square in Java 1.8.9, but support rectangular
        // inputs too so this helper follows imaging's swapped bounds at 90/270.
        val rotatedWidth = if (normalizedRotation == 90 || normalizedRotation == 270) source.height else source.width
        val rotatedHeight = if (normalizedRotation == 90 || normalizedRotation == 270) source.width else source.height
        val output = Bitmap.createBitmap(rotatedWidth, rotatedHeight, Bitmap.Config.ARGB_8888)

        for (y in 0 until rotatedHeight) {
            for (x in 0 until rotatedWidth) {
                // Swim's FlipH/FlipV are applied AFTER the rotation.
                val rotatedX = if (flipH) rotatedWidth - 1 - x else x
                val rotatedY = if (flipV) rotatedHeight - 1 - y else y

                val sourceX: Int
                val sourceY: Int
                when (normalizedRotation) {
                    0 -> {
                        sourceX = rotatedX
                        sourceY = rotatedY
                    }
                    90 -> {
                        // imaging.Rotate90: counter-clockwise.
                        sourceX = source.width - 1 - rotatedY
                        sourceY = rotatedX
                    }
                    180 -> {
                        sourceX = source.width - 1 - rotatedX
                        sourceY = source.height - 1 - rotatedY
                    }
                    else -> {
                        // imaging.Rotate270: 270 degrees counter-clockwise.
                        sourceX = rotatedY
                        sourceY = source.height - 1 - rotatedX
                    }
                }
                output.setPixel(x, y, source.getPixel(sourceX, sourceY))
            }
        }
        return output
    }

    private fun tintBedRegion(source: Bitmap, destination: Bitmap, region: android.graphics.Rect, tint: IntArray) {
        val left = region.left.coerceIn(0, source.width)
        val top = region.top.coerceIn(0, source.height)
        val right = region.right.coerceIn(0, source.width)
        val bottom = region.bottom.coerceIn(0, source.height)
        if (left >= right || top >= bottom) return
        for (y in top until bottom) {
            for (x in left until right) {
                val pixel = source.getPixel(x, y)
                val alpha = android.graphics.Color.alpha(pixel)
                if (alpha < 4) continue
                val gray = ((android.graphics.Color.red(pixel) * 299 +
                    android.graphics.Color.green(pixel) * 587 +
                    android.graphics.Color.blue(pixel) * 114 + 500) / 1000)
                val red = (gray * tint[0] * 3f / 256f).toInt().coerceAtMost(255)
                val green = (gray * tint[1] * 3f / 256f).toInt().coerceAtMost(255)
                val blue = (gray * tint[2] * 3f / 256f).toInt().coerceAtMost(255)
                destination.setPixel(x, y, android.graphics.Color.argb(alpha, red, green, blue))
            }
        }
    }

    /**
     * Reassembles the Java 1.8.9 main-menu logo. The right-hand atlas piece
     * contains transparent padding; trim that padding instead of emitting a
     * 310-pixel-wide logo canvas with an empty tail.
     */
    private fun convertTitleLogo(files: Map<String, ByteArray>, root: String, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>): Int {
        val bytes = files[root + "assets/minecraft/textures/gui/title/minecraft.png"] ?: return 0
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false }
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (source == null) { warnings += "The Java title/minecraft.png texture could not be decoded; Bedrock title.png was skipped."; return 0 }
        if (source.width % 256 != 0 || source.height % 256 != 0) {
            source.recycle(); warnings += "The Java title/minecraft.png atlas is not a supported 256-based texture; Bedrock title.png was skipped."; return 0
        }
        val scale = source.width / 256
        if (source.width < 155 * scale || source.height < 89 * scale) {
            source.recycle(); warnings += "The Java title/minecraft.png atlas is too small for its scaled logo regions; Bedrock title.png was skipped."; return 0
        }
        val pieceWidth = 155 * scale
        val pieceHeight = 44 * scale
        val rightTop = 45 * scale
        val rightBottom = 89 * scale
        var rightContentWidth = 0
        val rightPixels = IntArray(pieceWidth * pieceHeight)
        source.getPixels(rightPixels, 0, pieceWidth, 0, rightTop, pieceWidth, pieceHeight)
        for (y in 0 until pieceHeight) {
            for (x in pieceWidth - 1 downTo 0) {
                if (android.graphics.Color.alpha(rightPixels[y * pieceWidth + x]) > 0) {
                    rightContentWidth = maxOf(rightContentWidth, x + 1)
                    break
                }
            }
        }
        if (rightContentWidth == 0) {
            source.recycle()
            warnings += "The right-hand Java title logo piece is transparent; Bedrock title.png was skipped."
            return 0
        }
        val output = Bitmap.createBitmap(pieceWidth + rightContentWidth, pieceHeight, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(output)
        val paint = android.graphics.Paint().apply { isAntiAlias = false; isFilterBitmap = false; isDither = false }
        canvas.drawBitmap(source, android.graphics.Rect(0, 0, pieceWidth, pieceHeight),
            android.graphics.Rect(0, 0, pieceWidth, pieceHeight), paint)
        canvas.drawBitmap(source, android.graphics.Rect(0, rightTop, rightContentWidth, rightBottom),
            android.graphics.Rect(pieceWidth, 0, pieceWidth + rightContentWidth, pieceHeight), paint)
        bedrock["textures/ui/title.png"] = encodePng(output)
        output.recycle(); source.recycle()
        return 1
    }

    /**
     * Converts the classic MCPatcher 3x2 sky cross into Bedrock's six
     * overworld cubemap faces. Face placement and flips follow Swim Pack
     * Porter's BuildCubemap algorithm. It intentionally chooses one primary
     * sky image; timed overlays/blending rules need a separate Bedrock design.
     */
    data class SkyAvailability(val day: Boolean, val night: Boolean) { val any get() = day || night }

    /** Scans recognized OptiFine/MCPatcher sky paths without extracting image data. */
    private data class SkyLayerSpec(val sourcePath: String, val index: Int, val values: Map<String, String>, val fallbackPhase: String? = null)
    private fun skyPrefixes(root: String) = listOf(root + "assets/minecraft/optifine/sky/world0/", root + "assets/minecraft/mcpatcher/sky/world0/")
    private fun parseSkyProperties(bytes: ByteArray): Map<String, String> {
        val result = linkedMapOf<String, String>()
        bytes.toString(Charsets.UTF_8).lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) return@forEach
            val split = line.indexOf('=').takeIf { it >= 0 } ?: line.indexOf(':')
            if (split > 0) result[line.substring(0, split).trim()] = line.substring(split + 1).trim()
        }
        return result
    }
    private fun resolveSkySource(propertiesPath: String, index: Int, values: Map<String, String>, root: String): String {
        val raw = values["source"]?.trim()?.replace('\\', '/')?.takeIf { it.isNotEmpty() } ?: propertiesPath.substringBeforeLast('/') + "/sky" + index + ".png"
        val candidate = when {
            raw.startsWith("~/") -> root + "assets/minecraft/optifine/" + raw.removePrefix("~/")
            raw.startsWith("./") -> propertiesPath.substringBeforeLast('/') + "/" + raw.removePrefix("./")
            raw.contains(':') -> root + "assets/" + raw.substringBefore(':') + "/" + raw.substringAfter(':').removePrefix("/")
            else -> root + "assets/minecraft/" + raw.removePrefix("/")
        }.replace("//", "/")
        return if (candidate.endsWith(".png", true)) candidate else "$candidate.png"
    }
    private fun readSkyLayers(files: Map<String, ByteArray>, root: String): List<SkyLayerSpec> {
        val prefixes = skyPrefixes(root)
        val properties = files.keys.filter { path -> prefixes.any { path.startsWith(it) } && Regex("sky[0-9]+\\.properties$", RegexOption.IGNORE_CASE).containsMatchIn(path.substringAfterLast('/')) }
            .sortedBy { Regex("sky([0-9]+)\\.properties$", RegexOption.IGNORE_CASE).find(it.substringAfterLast('/'))?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE }
        if (properties.isNotEmpty()) return properties.mapNotNull { path ->
            val index = Regex("sky([0-9]+)\\.properties$", RegexOption.IGNORE_CASE).find(path.substringAfterLast('/'))?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val values = parseSkyProperties(files[path] ?: return@mapNotNull null)
            SkyLayerSpec(resolveSkySource(path, index, values, root), index, values)
        }
        return files.keys.filter { path -> prefixes.any { path.startsWith(it) } && path.endsWith(".png", true) }.sorted().mapNotNull { path ->
            val name = path.substringAfterLast('/').substringBeforeLast('.')
            val phase = when { name.startsWith("cloud", true) -> "day"; name.startsWith("starfield", true) -> "night"; else -> null } ?: return@mapNotNull null
            SkyLayerSpec(path, 0, emptyMap(), phase)
        }
    }
    private fun parseSkyTime(value: String?): Int? {
        if (value == null) return null
        val m = Regex("^\\s*(\\d{1,2}):(\\d{2})\\s*$").matchEntire(value) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: return null
        if (h !in 0..23 || min !in 0..59) return null
        return h * 60 + min
    }
    private fun skyClockwise(from: Int, to: Int) = (to - from + 1440) % 1440
    private fun skyFade(values: Map<String, String>, time: Int, warnings: MutableSet<String>): Float {
        val start = parseSkyTime(values["startFadeIn"]); val full = parseSkyTime(values["endFadeIn"]); val end = parseSkyTime(values["endFadeOut"])
        if (start == null && full == null && end == null) return 1f
        if (start == null || full == null || end == null) { warnings += "An OptiFine sky layer has incomplete/invalid fade times; it was treated as always visible."; return 1f }
        val inLength = skyClockwise(start, full); val outLength = skyClockwise(full, end)
        if (inLength == 0 || outLength == 0) { warnings += "An OptiFine sky layer has zero-length fade times; it was treated as always visible."; return 1f }
        val outStart = (full + outLength / 2) % 1440
        val fromStart = skyClockwise(start, time)
        if (fromStart <= inLength) return fromStart.toFloat() / inLength
        if (skyClockwise(full, time) <= skyClockwise(full, outStart)) return 1f
        val fromOut = skyClockwise(outStart, time)
        if (fromOut <= skyClockwise(outStart, end)) return 1f - fromOut.toFloat() / skyClockwise(outStart, end).coerceAtLeast(1)
        return 0f
    }
    private fun skyLayerBrightness(spec: SkyLayerSpec, time: Int, warnings: MutableSet<String>): Float {
        spec.fallbackPhase?.let { return if ((it == "day" && time in listOf(360, 720, 1080)) || (it == "night" && time == 0)) 1f else 0f }
        val weather = spec.values["weather"]?.split(Regex("\\s+"))?.filter(String::isNotBlank)
        if (weather != null && "clear" !in weather) return 0f
        val days = spec.values["days"]
        if (days != null && days.split(Regex("\\s+")).none { it == "0" || it.startsWith("0-") || it.endsWith("-0") }) return 0f
        if (spec.values.containsKey("biomes") || spec.values.containsKey("heights")) warnings += "OptiFine biome/height sky conditions cannot be evaluated without a target world location; affected layers were included."
        return skyFade(spec.values, time, warnings)
    }
    private fun inferSkyRoot(paths: Set<String>): String {
        val path = paths.firstOrNull { "/assets/minecraft/optifine/sky/world0/" in it || "/assets/minecraft/mcpatcher/sky/world0/" in it }
            ?: paths.firstOrNull { it.startsWith("assets/minecraft/optifine/sky/world0/") || it.startsWith("assets/minecraft/mcpatcher/sky/world0/") } ?: return ""
        val at = path.indexOf("assets/")
        return if (at > 0) path.substring(0, at) else ""
    }
    fun detectSkyAvailability(input: InputStream): SkyAvailability {
        val files = linkedMapOf<String, ByteArray>()
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name.replace('\\', '/')
                    if (name.endsWith(".properties", true) || name.endsWith(".png", true)) {
                        val out = ByteArrayOutputStream(); val buffer = ByteArray(8192)
                        while (true) { val n = zip.read(buffer); if (n <= 0) break; if (out.size() + n > 32 * 1024 * 1024) break; out.write(buffer, 0, n) }
                        files[name] = out.toByteArray()
                    }
                }
                zip.closeEntry(); entry = zip.nextEntry
            }
        }
        val layers = readSkyLayers(files, inferSkyRoot(files.keys))
        if (layers.isEmpty()) return SkyAvailability(false, false)
        val warnings = linkedSetOf<String>()
        fun available(time: Int) = layers.any { files.containsKey(it.sourcePath) && skyLayerBrightness(it, time, warnings) > 0f }
        val fallbackDay = layers.any { it.fallbackPhase == "day" && files.containsKey(it.sourcePath) }
        val fallbackNight = layers.any { it.fallbackPhase == "night" && files.containsKey(it.sourcePath) }
        return SkyAvailability(available(720) || fallbackDay, available(0) || fallbackNight)
    }
    private fun convertSky(files: Map<String, ByteArray>, root: String, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>, selection: String, manifestSubpacks: JSONArray): Int {
        val layers = readSkyLayers(files, root)
        if (layers.isEmpty()) {
            if (files.keys.any { path -> skyPrefixes(root).any { path.startsWith(it) } && path.endsWith(".png", true) }) warnings += "Sky PNGs were found, but no numbered OptiFine sky properties or recognized cloud*/starfield* fallback images were found."
            return 0
        }
        val phases = when (selection) {
            "day" -> listOf("day" to 720)
            "night" -> listOf("night" to 0)
            "daynight", "both" -> listOf("day" to 720, "night" to 0)
            else -> emptyList()
        }
        if (phases.isEmpty()) return 0
        fun render(time: Int): List<Bitmap> {
            val output = arrayOfNulls<Bitmap>(6)
            for (spec in layers.sortedBy { it.index }) {
                val brightness = skyLayerBrightness(spec, time, warnings)
                if (brightness <= 0f) continue
                val bytes = files[spec.sourcePath]
                if (bytes == null) { warnings += "OptiFine sky layer " + spec.index + " references missing source '" + spec.sourcePath.substringAfterLast('/') + "'."; continue }
                val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false })
                if (source == null) { warnings += "Could not decode OptiFine sky source '" + spec.sourcePath.substringAfterLast('/') + "'."; continue }
                val w = source.width / 3; val h = source.height / 2
                if (w <= 0 || w != h || source.width != w * 3 || source.height != h * 2) { source.recycle(); warnings += "OptiFine sky source '" + spec.sourcePath.substringAfterLast('/') + "' is not a valid 3x2 cubemap cross."; continue }
                if (spec.values["rotate"]?.equals("false", true) != true && (spec.values["speed"]?.toFloatOrNull() ?: 1f) != 0f) warnings += "Sky layer " + spec.index + " uses time-based 3D rotation; its orientation is not yet rasterized in this snapshot."
                val rects = arrayOf(intArrayOf(w*2,0,w,h),intArrayOf(0,h,w,h),intArrayOf(w,h,w,h),intArrayOf(w*2,h,w,h),intArrayOf(w,0,w,h),intArrayOf(0,0,w,h))
                for (i in 0..5) {
                    val r = rects[i]; val tile = Bitmap.createBitmap(source,r[0],r[1],r[2],r[3]); val src = IntArray(w*h); tile.getPixels(src,0,w,0,0,w,h); tile.recycle()
                    val prev = output[i]
                    val dst = if (prev == null) IntArray(w*h) else IntArray(w*h).also { prev.getPixels(it,0,w,0,0,w,h) }
                    compositeSkyPixels(dst,src,brightness,spec.values["blend"] ?: "add")
                    if (prev == null) output[i] = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888).also { it.setPixels(dst,0,w,0,0,w,h) } else prev.setPixels(dst,0,w,0,0,w,h)
                }
                source.recycle()
            }
            return output.map { it ?: Bitmap.createBitmap(16,16,Bitmap.Config.ARGB_8888) }
        }
        val rendered = phases.mapNotNull { (phase,time) ->
            val faces = render(time)
            if (faces.none { it.width > 16 }) { faces.forEach { it.recycle() }; warnings += "No usable OptiFine sky layers were available for the " + phase + " snapshot."; null } else phase to faces
        }
        if (rendered.isEmpty()) return 0
        val subpacks = rendered.size > 1
        if (subpacks) rendered.forEachIndexed { index, item ->
            val phaseName = item.first.replaceFirstChar { it.uppercase() }
            val displayName = when (item.first) {
                "day" -> "§l§eDay §bSky"
                "night" -> "§l§8Night §bSky"
                else -> "$phaseName Sky"
            }
            manifestSubpacks.put(JSONObject().put("folder_name", phaseName + "Sky").put("name", displayName).put("memory_tier", index))
        }
        var written = 0
        for ((phase,faces) in rendered) for (i in 0..5) {
            val face = faces[i]
            if (face.width <= 16) { face.recycle(); continue }
            val finalFace = if (i >= 4) Bitmap.createBitmap(face,0,0,face.width,face.height,Matrix().apply { postScale(-1f,-1f) },false).also { face.recycle() } else face
            val out = ByteArrayOutputStream(); finalFace.compress(Bitmap.CompressFormat.PNG,100,out); finalFace.recycle()
            val folder = if (!subpacks) "" else "subpacks/" + phase.replaceFirstChar { it.uppercase() } + "Sky/"
            bedrock[folder + "textures/environment/overworld_cubemap/cubemap_" + i + ".png"] = out.toByteArray(); written++
        }
        return written
    }
    private fun compositeSkyPixels(base: IntArray, layer: IntArray, brightness: Float, blendName: String) {
        val mode = blendName.lowercase()
        for (i in base.indices) {
            val dst=base[i]; val src=layer[i]; val alpha=((src ushr 24) and 255)/255f
            val amount=(alpha * if (mode=="replace") 1f else brightness).coerceIn(0f,1f)
            if (amount<=0f) continue
            fun ch(shift:Int):Int {
                val d=((dst ushr shift) and 255)/255f; val s=((src ushr shift) and 255)/255f
                val mixed=when(mode) {
                    "subtract" -> (d-s).coerceAtLeast(0f)
                    "multiply" -> d*s
                    "dodge" -> if(s>=1f) 1f else (d/(1f-s)).coerceAtMost(1f)
                    "burn" -> if(s<=0f) 0f else (1f-(1f-d)/s).coerceAtLeast(0f)
                    "screen" -> 1f-(1f-d)*(1f-s)
                    "overlay" -> if(d<0.5f) 2f*d*s else 1f-2f*(1f-d)*(1f-s)
                    else -> (d+s).coerceAtMost(1f)
                }
                val v=when(mode) { "replace" -> s; "alpha" -> d*(1f-amount)+s*amount; else -> d*(1f-amount)+mixed*amount }
                return (v.coerceIn(0f,1f)*255f).toInt()
            }
            val oldA=((dst ushr 24) and 255)/255f
            val outA=if(mode=="replace") amount else amount+oldA*(1f-amount)
            base[i]=((outA*255f).toInt() shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }

    /**
     * Copies Java OGG files and translates simple sounds.json events to
     * Bedrock sounds/sound_definitions.json. Event aliases and complex Java
     * sound semantics are intentionally reported, not guessed.
     */
    private fun convertSounds(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Pair<Int, Int> {
        val soundFiles = files.keys.filter { it.startsWith("${root}assets/") && "/sounds/" in it && it.endsWith(".ogg", true) }
        val mappedFiles = linkedMapOf<String, String>()
        var copied = 0
        for (path in soundFiles) {
            val relative = path.removePrefix(root)
            val parts = relative.split('/')
            val soundIndex = parts.indexOf("sounds")
            if (soundIndex < 0 || soundIndex + 1 >= parts.size) continue
            val namespace = parts[1]
            val relativeSound = parts.drop(soundIndex + 1).joinToString("/")
            val withoutExtension = relativeSound.removeSuffix(".ogg")
            val target = "sounds/${if (namespace == "minecraft") "" else "$namespace/"}$withoutExtension.ogg"
            val bytes = files[path] ?: continue
            if (bedrock.putIfAbsent(target, bytes) == null) {
                mappedFiles["$namespace:$withoutExtension"] = target.removeSuffix(".ogg")
                copied++
            } else {
                warnings += "Sound path collision at $target; the first file was kept."
            }
        }

        val definitions = JSONObject()
        var skipped = 0
        for ((path, bytes) in files) {
            val relative = path.removePrefix(root)
            if (!relative.startsWith("assets/") || !relative.endsWith("/sounds.json")) continue
            val namespace = relative.removePrefix("assets/").substringBefore('/')
            val source = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
            if (source == null) {
                warnings += "Could not parse $relative; its sound events were skipped."
                skipped++
                continue
            }
            val keys = source.keys()
            while (keys.hasNext()) {
                val eventName = keys.next()
                val event = source.optJSONObject(eventName) ?: continue
                val sourceSounds = event.optJSONArray("sounds") ?: continue
                val bedrockSounds = JSONArray()
                for (i in 0 until sourceSounds.length()) {
                    val item = sourceSounds.opt(i)
                    val soundName = when (item) {
                        is String -> item
                        is JSONObject -> {
                            if (item.optString("type", "file") != "file") {
                                warnings += "Sound event $namespace:$eventName uses an event reference that was not converted."
                                null
                            } else item.optString("name").takeIf(String::isNotBlank)
                        }
                        else -> null
                    } ?: continue
                    val normalized = soundName.removeSuffix(".ogg")
                    val mapped = mappedFiles["$namespace:$normalized"]
                    if (mapped == null) {
                        warnings += "Sound event $namespace:$eventName references missing or unsupported sound '$soundName'."
                        continue
                    }
                    val sourceObject = item as? JSONObject
                    val outputSound = JSONObject().put("name", mapped)
                    if (sourceObject?.has("stream") == true) outputSound.put("stream", sourceObject.optBoolean("stream"))
                    if (sourceObject?.has("weight") == true) outputSound.put("weight", sourceObject.optInt("weight", 1))
                    if (sourceObject?.has("volume") == true) outputSound.put("volume", sourceObject.optDouble("volume", 1.0))
                    bedrockSounds.put(outputSound)
                    if (sourceObject?.has("pitch") == true || sourceObject?.has("attenuation_distance") == true) {
                        warnings += "Some Java sound settings for $namespace:$eventName (such as pitch/attenuation) cannot be represented exactly in the generated Bedrock definition."
                    }
                }
                if (bedrockSounds.length() > 0) {
                    val eventId = if (namespace == "minecraft") eventName else "$namespace.$eventName"
                    val category = event.optString("category", "sound").let {
                        if (it in setOf("master", "music", "record", "weather", "hostile", "neutral", "player", "block", "ambient", "voice", "ui")) it else "sound"
                    }
                    definitions.put(eventId, JSONObject().put("category", category).put("sounds", bedrockSounds))
                } else {
                    skipped++
                }
            }
        }
        if (definitions.length() > 0) {
            bedrock["sounds/sound_definitions.json"] = JSONObject()
                .put("format_version", "1.14.0")
                .put("sound_definitions", definitions)
                .toString(2).toByteArray(Charsets.UTF_8)
        }
        return copied to skipped
    }

    /** Converts simple Java lang JSON dictionaries into Bedrock .lang files. */
    private fun convertLanguages(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        val translations = linkedMapOf<String, MutableMap<String, String>>()
        var convertedFiles = 0
        for ((path, bytes) in files) {
            val relative = path.removePrefix(root)
            if (!relative.startsWith("assets/") || "/lang/" !in relative || !relative.endsWith(".json", true)) continue
            val parts = relative.split('/')
            val langIndex = parts.indexOf("lang")
            if (langIndex < 0 || langIndex + 1 >= parts.size) continue
            val locale = parts.last().removeSuffix(".json")
            val json = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
            if (json == null) {
                warnings += "Could not parse language file $relative; it was skipped."
                continue
            }
            val destination = translations.getOrPut(locale) { linkedMapOf() }
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = json.opt(key)
                if (value is String) {
                    if (destination.containsKey(key)) warnings += "Duplicate translation key '$key' in $locale; the later value was used."
                    destination[key] = value
                } else {
                    warnings += "Non-string translation value '$key' in $relative was skipped."
                }
            }
            convertedFiles++
        }
        for ((locale, entries) in translations) {
            val content = entries.toSortedMap().entries.joinToString("\n") { (key, value) ->
                "$key=${value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "")}"
            } + "\n"
            bedrock["texts/$locale.lang"] = content.toByteArray(Charsets.UTF_8)
        }
        if (translations.isNotEmpty()) {
            bedrock["texts/languages.json"] = JSONArray(translations.keys.sorted()).toString(2).toByteArray(Charsets.UTF_8)
        }
        return convertedFiles
    }

    /** Remove Java-only folders that have no Bedrock resource-pack role. */
    private fun convertJavaContainerUi(
        files: Map<String, ByteArray>, root: String, bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>, javaLayoutResourcesZip: ByteArray?
    ): Int {
        val sourcePrefix = "${root}assets/minecraft/textures/gui/container/"
        val sourceContainers = files.filterKeys { it.startsWith(sourcePrefix) }
        if (javaLayoutResourcesZip == null) {
            warnings += "Java layout resources were not bundled; Java inventory layout could not be installed."
            return 0
        }
        val archive = linkedMapOf<String, ByteArray>()
        ZipInputStream(javaLayoutResourcesZip.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) safePath(entry.name)?.let { archive[it] = zip.readBytesBounded(MAX_UNCOMPRESSED.toLong()) }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        fun copyPrefix(source: String, target: String) {
            archive.filterKeys { it.startsWith(source) }.forEach { (path, bytes) ->
                val suffix = path.removePrefix(source)
                if (suffix.isNotEmpty()) bedrock[target + suffix] = bytes
            }
        }
        // Install the complete Java layout resource set. Its ui definitions and
        // every uidx section (including HUD, main screens and widgets) are designed
        // to work together, so do not cherry-pick or rewrite this resource tree.
        archive.filterKeys { it.startsWith("ui/") || it.startsWith("uidx/") }
            .forEach { (path, bytes) -> bedrock[path] = bytes }
        copyPrefix("textures_uidx/uidx/", "textures/uidx/")
        copyPrefix("recipe_book/", "assets/uidx/textures/gui/container/recipe_book/")
        // Install bundled Java-layout container backgrounds as fallbacks.
        copyPrefix("container/", "assets/minecraft/textures/gui/container/")
        for ((path, bytes) in sourceContainers) {
            val relative = path.removePrefix(sourcePrefix)
            if (relative.isBlank() || !relative.endsWith(".png", true)) continue
            val targetName = relative
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bitmap == null) { warnings += "Java inventory layout could not decode container texture '$relative'."; continue }
            try {
                val dimensions = intArrayOf(256, 512, 1024, 2048, 4096, 8192)
                val averageDimension = (bitmap.width + bitmap.height) / 2
                val dimension = dimensions.minBy { kotlin.math.abs(it - averageDimension) }
                val output = if (bitmap.width == dimension && bitmap.height == dimension) bitmap else Bitmap.createScaledBitmap(bitmap, dimension, dimension, false)
                bedrock["assets/minecraft/textures/gui/container/$targetName"] = encodePng(output)
                if (output !== bitmap) output.recycle()
            } finally { bitmap.recycle() }
        }
        val generic = bedrock["assets/minecraft/textures/gui/container/generic_54.png"]
        if (generic != null) {
            // Match Swim Porter's container UI fallback: generic_54 supplies
            // generic chest, ender chest and small-chest background assets.
            bedrock["assets/uidx/textures/gui/container/generic_54.png"] = generic
            bedrock["assets/uidx/textures/gui/container/ender_chest.png"] = generic
            bedrock["assets/uidx/textures/gui/container/small_chest.png"] = generic
        } else {
            warnings += "Java layout has no generic_54.png fallback texture."
        }
        val globalPath = "ui/_global_variables.json"
        val global = bedrock[globalPath]?.toString(Charsets.UTF_8)
        if (global != null) {
            var updated = global ?: ""
            val containerPrefix = "assets/minecraft/textures/gui/container/"
            val containerAssets = bedrock.filterKeys {
                it.startsWith(containerPrefix) && it.endsWith(".png", true)
            }
            val validDimensions = intArrayOf(256, 512, 1024, 2048, 4096, 8192)
            for ((path, bytes) in containerAssets) {
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                val averageDimension = (bitmap.width + bitmap.height) / 2
                val dimension = if (bitmap.width == bitmap.height && bitmap.width in validDimensions) {
                    bitmap.width
                } else {
                    validDimensions.minBy { kotlin.math.abs(it - averageDimension) }
                }
                if (bitmap.width != dimension || bitmap.height != dimension) {
                    val resized = Bitmap.createScaledBitmap(bitmap, dimension, dimension, false)
                    bedrock[path] = encodePng(resized)
                    if (resized !== bitmap) resized.recycle()
                }
                bitmap.recycle()
                val fileName = path.removePrefix(containerPrefix).substringAfterLast('/').removeSuffix(".png")
                    .let { if (it == "blast_furnace" || it == "smoker") "furnace" else it }
                val variable = "\$" + fileName + "_resolution"
                updated = updated.replace("\"" + variable + "\": \"256x\",", "\"" + variable + "\": \"" + dimension + "x\",")
            }
            bedrock[globalPath] = updated.toByteArray(Charsets.UTF_8)
        } else warnings += "Java layout resources archive is missing ui/_global_variables.json; container texture resolution variables may not be updated."

        if (sourceContainers.isEmpty()) warnings += "No Java container textures were found; bundled Java layout defaults were installed."
        return sourceContainers.size
    }


    /**
     * Recolors only the shared menu-button label template, not button textures
     * or ordinary labels. The Java layout has its own UIDX button templates;
     * the Bedrock layout uses the vanilla common_buttons JSON template.
     */
    private fun applyMenuButtonTextFix(
        bedrock: MutableMap<String, ByteArray>,
        inventoryLayout: String,
        warnings: MutableSet<String>
    ) {
        if (inventoryLayout == "java") {
            val path = "uidx/common_sections/ui_template_buttons.uidx"
            val source = bedrock[path]?.toString(Charsets.UTF_8)
            if (source == null) {
                warnings += "Fix Menu Button Text was enabled, but the Java UI button template was not found."
                return
            }
            var updated = source
            val replacements = listOf(
                "\"\$text_color\": \"\$main_menu_button_default_color" to "\"\$text_color\": \"#FFFFFF",
                "\"\$text_color\": \"\$main_menu_button_hover_color" to "\"\$text_color\": \"#FFFFFF",
                "\"\$text_color\": \"\$main_menu_button_preesed_color" to "\"\$text_color\": \"#FFFFFF",
                "\"\$text_color\": \"\$main_menu_button_locked_color" to "\"\$text_color\": \"#FFFFFF"
            )
            var changed = 0
            for ((old, new) in replacements) {
                val count = updated.split(old).size - 1
                if (count > 0) {
                    updated = updated.replace(old, new)
                    changed += count
                }
            }
            if (changed == 0) warnings += "Fix Menu Button Text was enabled, but no Java menu-button text color variables matched the bundled UIDX template."
            else bedrock[path] = updated.toByteArray(Charsets.UTF_8)
        } else {
            val defsPath = "ui/_ui_defs.json"
            val source = bedrock[defsPath]?.toString(Charsets.UTF_8)
            if (source == null) {
                warnings += "Fix Menu Button Text was enabled, but ui/_ui_defs.json was not found."
                return
            }
            val uiFile = "ui/menu_button_text_fix.json"
            val pattern = Regex("(\\\"ui_defs\\\"\\s*:\\s*\\[)")
            val match = pattern.find(source)
            if (match == null) {
                warnings += "Fix Menu Button Text was enabled, but the UI definition index could not be updated."
                return
            }
            val updatedDefs = if (source.contains("\"$uiFile\"")) source else {
                source.replaceRange(match.range.last + 1, match.range.last + 1, "\n    \"$uiFile\",")
            }
            val labelOverride = """{
  "namespace": "common_buttons",
  "new_ui_binding_button_label": {
    "type": "label",
    "layer": 2,
    "text": "${'button_text",
    "color": "#FFFFFF",
    "\$font_type|default": "default",
    "font_type": "\$font_type",
    "font_size": "\$button_font_size",
    "\$button_font_scale_factor|default": 1.0,
    "font_scale_factor": "\$button_font_scale_factor",
    "\$button_font_size|default": "normal",
    "\$new_ui_label_offset|default": "\$button_offset",
    "offset": "\$new_ui_label_offset",
    "\$anchor|default": "center",
    "anchor_from": "\$anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text",
    "color": "#FFFFFF",
    "${'font_type|default": "default",
    "font_type": "\$font_type",
    "font_size": "\$button_font_size",
    "\$button_font_scale_factor|default": 1.0,
    "font_scale_factor": "\$button_font_scale_factor",
    "\$button_font_size|default": "normal",
    "\$new_ui_label_offset|default": "\$button_offset",
    "offset": "\$new_ui_label_offset",
    "\$anchor|default": "center",
    "anchor_from": "\$anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}font_type|default": "default",
    "font_type": "${'font_type",
    "font_size": "\$button_font_size",
    "\$button_font_scale_factor|default": 1.0,
    "font_scale_factor": "\$button_font_scale_factor",
    "\$button_font_size|default": "normal",
    "\$new_ui_label_offset|default": "\$button_offset",
    "offset": "\$new_ui_label_offset",
    "\$anchor|default": "center",
    "anchor_from": "\$anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}font_type",
    "font_size": "${'button_font_size",
    "\$button_font_scale_factor|default": 1.0,
    "font_scale_factor": "\$button_font_scale_factor",
    "\$button_font_size|default": "normal",
    "\$new_ui_label_offset|default": "\$button_offset",
    "offset": "\$new_ui_label_offset",
    "\$anchor|default": "center",
    "anchor_from": "\$anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_font_size",
    "${'button_font_scale_factor|default": 1.0,
    "font_scale_factor": "\$button_font_scale_factor",
    "\$button_font_size|default": "normal",
    "\$new_ui_label_offset|default": "\$button_offset",
    "offset": "\$new_ui_label_offset",
    "\$anchor|default": "center",
    "anchor_from": "\$anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_font_scale_factor|default": 1.0,
    "font_scale_factor": "${'button_font_scale_factor",
    "\$button_font_size|default": "normal",
    "\$new_ui_label_offset|default": "\$button_offset",
    "offset": "\$new_ui_label_offset",
    "\$anchor|default": "center",
    "anchor_from": "\$anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_font_scale_factor",
    "${'button_font_size|default": "normal",
    "\$new_ui_label_offset|default": "\$button_offset",
    "offset": "\$new_ui_label_offset",
    "\$anchor|default": "center",
    "anchor_from": "\$anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_font_size|default": "normal",
    "${'new_ui_label_offset|default": "\$button_offset",
    "offset": "\$new_ui_label_offset",
    "\$anchor|default": "center",
    "anchor_from": "\$anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}new_ui_label_offset|default": "${'button_offset",
    "offset": "\$new_ui_label_offset",
    "\$anchor|default": "center",
    "anchor_from": "\$anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_offset",
    "offset": "${'new_ui_label_offset",
    "\$anchor|default": "center",
    "anchor_from": "\$anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}new_ui_label_offset",
    "${'anchor|default": "center",
    "anchor_from": "\$anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}anchor|default": "center",
    "anchor_from": "${'anchor",
    "anchor_to": "\$anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}anchor",
    "anchor_to": "${'anchor",
    "shadow": false,
    "\$button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}anchor",
    "shadow": false,
    "${'button_text_size|default": [ "default", "default" ],
    "size": "\$button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text_size|default": [ "default", "default" ],
    "size": "${'button_text_size",
    "\$button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text_size",
    "${'button_text_max_size|default": [ "100%", 10 ],
    "max_size": "\$button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text_max_size|default": [ "100%", 10 ],
    "max_size": "${'button_text_max_size",
    "\$text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text_max_size",
    "${'text_alignment|default": "center",
    "text_alignment": "\$text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}text_alignment|default": "center",
    "text_alignment": "${'text_alignment",
    "\$tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}text_alignment",
    "${'tts_section_header|default": "",
    "tts_section_header": "\$tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}tts_section_header|default": "",
    "tts_section_header": "${'tts_section_header",
    "\$button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}tts_section_header",
    "${'button_text_collection_details|default": "none",
    "\$button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text_collection_details|default": "none",
    "${'button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "\$button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text_collection_prefix|default": "",
    "bindings": [
      {
        "binding_type": "${'button_text_collection_details",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text_collection_details",
        "binding_collection_name": "${'button_text_grid_collection_name",
        "binding_collection_prefix": "\$button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text_grid_collection_name",
        "binding_collection_prefix": "${'button_text_collection_prefix"
      },
      {
        "binding_type": "\$button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text_collection_prefix"
      },
      {
        "binding_type": "${'button_text_binding_type",
        "binding_condition": "\$button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text_binding_type",
        "binding_condition": "${'button_binding_condition",
        "binding_collection_name": "\$button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_binding_condition",
        "binding_collection_name": "${'button_text_grid_collection_name",
        "binding_name": "\$button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text_grid_collection_name",
        "binding_name": "${'button_text",
        "binding_name_override": "\$button_text"
      }
    ]
  }
}}button_text",
        "binding_name_override": "${'button_text"
      }
    ]
  }
}}button_text"
      }
    ]
  }
}"""
            bedrock[defsPath] = updatedDefs.toByteArray(Charsets.UTF_8)
            bedrock[uiFile] = labelOverride.toByteArray(Charsets.UTF_8)
        }
    }

    private fun removeObsoleteJavaAssets(bedrock: MutableMap<String, ByteArray>, removeContainer: Boolean) {
        val obsoleteFolders = setOf(
            "particles", "forcefield", "server_selection", "book", "demo_background",
            "stream_indicator", "spectator_widgets", "title", "presets", "container",
            "achievement", "lunar"
        )
        val explicitRemovals = setOf(
            "textures/particles/footprint.png",
            "textures/gui/stream_indicator.png",
            "textures/gui/spectator_widgets.png",
            "textures/gui/server_selection.png",
            "textures/gui/resource_packs.png",
            "textures/gui/demo_background.png",
            "textures/gui/book.png",
            "textures/entity/arrow.png"
        )
        val remove = bedrock.keys.filter { path ->
            val segments = path.split('/')
            path in explicitRemovals ||
                segments.any { it in obsoleteFolders && (it != "container" || removeContainer) } ||
                (segments.contains("gui") && segments.contains("resource_packs")) ||
                (segments.contains("textures") && segments.contains("effect"))
        }
        remove.forEach { bedrock.remove(it) }
    }

    private fun safePath(raw: String): String? {
        val normalized = raw.replace('\\', '/')
        if (normalized.startsWith('/') || normalized.matches(Regex("^[A-Za-z]:.*")) ||
            normalized.split('/').any { it == ".." }) return null
        return normalized.removePrefix("./")
    }

    private fun InputStream.readBytesBounded(remaining: Long): ByteArray {
        if (remaining <= 0) error("Pack exceeds the 256 MB extraction safety limit.")
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count == -1) break
            if (out.size().toLong() + count > remaining) error("Pack exceeds the 256 MB extraction safety limit.")
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun detectRoot(files: Map<String, ByteArray>): String? {
        val candidates = linkedSetOf<String>()
        candidates += ""
        for (path in files.keys) {
            val marker = path.indexOf("assets/")
            if (marker >= 0) candidates += path.substring(0, marker)
        }
        return candidates.firstOrNull { prefix ->
            files.containsKey("${prefix}pack.mcmeta") &&
                files.keys.any { it.startsWith("${prefix}assets/") && it.removePrefix("${prefix}assets/").count { ch -> ch == '/' } >= 1 }
        } ?: candidates.firstOrNull { prefix ->
            files.keys.any { it.startsWith("${prefix}assets/") }
        }
    }

    private fun detectPackFormat(meta: ByteArray?): String {
        if (meta == null) return "Unknown"
        return runCatching {
            JSONObject(meta.toString(Charsets.UTF_8))
                .optJSONObject("pack")?.opt("pack_format")?.toString() ?: "Unknown"
        }.getOrDefault("Unknown")
    }

    private fun extractJavaDescription(meta: ByteArray?): String {
        val value = runCatching {
            if (meta == null) null else JSONObject(meta.toString(Charsets.UTF_8)).optJSONObject("pack")?.opt("description")
        }.getOrNull()
        val original = when (value) {
            is String -> value
            is JSONArray, is JSONObject -> value.toString()
            else -> ""
        }
        return if (original.isEmpty()) "§ePorted By §b@B0ltBlade_" else original + "\n§ePorted By §b@B0ltBlade_"
    }

    private fun createManifest(name: String, sourceVersion: String, description: String, subpacks: JSONArray): String {
        return JSONObject().apply {
            put("format_version", 2)
            put("header", JSONObject().apply {
                put("name", name)
                put("description", description)
                put("uuid", UUID.randomUUID().toString())
                put("version", JSONArray(listOf(1, 0, 0)))
                put("min_engine_version", JSONArray(listOf(1, 20, 0)))
            })
            put("modules", JSONArray().put(JSONObject().apply {
                put("type", "resources")
                put("uuid", UUID.randomUUID().toString())
                put("version", JSONArray(listOf(1, 0, 0)))
                put("description", description)
            }))
            if (subpacks.length() > 0) put("subpacks", subpacks)
        }.toString(2)
    }
}
