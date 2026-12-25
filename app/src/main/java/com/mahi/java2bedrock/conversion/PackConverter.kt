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

    fun convert(input: InputStream, output: OutputStream, requestedName: String, guiBasePng: ByteArray? = null, portingStuffZip: ByteArray? = null, fallbackUiZip: ByteArray? = null): Result {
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
        val armorCount = convertArmor(files, root, bedrock, warnings)
        val containerUiCount = convertContainerUi(files, root, bedrock, warnings)
        val portingUiCount = copyPortingStuff(portingStuffZip, bedrock, warnings)
        val fallbackUiCount = copyFallbackUiAssets(fallbackUiZip, bedrock, warnings)
        val creativeUiCount = convertCreativeInventoryUi(files, root, bedrock, warnings)
        val widgetUiCount = convertWidgetUiAssets(files, root, bedrock, warnings)
        val guiAtlasCount = convertGuiAtlas(files, root, bedrock, guiBasePng, warnings)
        val uiAssetCount = containerUiCount + portingUiCount + fallbackUiCount + creativeUiCount + widgetUiCount
        if (files.containsKey("${root}pack.png")) bedrock["pack_icon.png"] = files.getValue("${root}pack.png")

        val fontCount = convertFonts(files, root, bedrock, warnings)
        val miscCount = convertMiscAssets(files, root, bedrock, warnings)
        val skyFaceCount = convertSky(files, root, bedrock, warnings)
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
        if (files.keys.any { it.endsWith(".mcmeta") }) {
            warnings += "Minecraft .mcmeta files were detected. Animation metadata conversion is reserved for Stage 3; other metadata may also need manual adaptation."
        }

        if (textureCount == 0) warnings += "No PNG textures were found in a recognized Java assets/<namespace>/textures directory."
        if (soundResult.first == 0 && files.keys.any { it.contains("/sounds/") }) {
            warnings += "Sound files were found but none could be mapped to a supported OGG sound definition."
        }

        val packName = requestedName.trim().ifBlank { "Converted Java Pack" }.take(64)
        bedrock["manifest.json"] = createManifest(packName, sourceVersion).toByteArray(Charsets.UTF_8)
        bedrock["conversion_report.txt"] = buildString {
            appendLine("Java2Bedrock Porter 0.2.0")
            appendLine("Source pack format: $sourceVersion")
            appendLine("Converted PNG textures: $textureCount")
            appendLine("Converted OGG sound files: ${soundResult.first}")
            appendLine("Converted language files: $languageCount")
            appendLine("Converted font images: $fontCount")
            appendLine("Converted miscellaneous assets: $miscCount")
            appendLine("Generated sky cubemap faces: $skyFaceCount")
            appendLine("Converted wearable armor textures: $armorCount")
            appendLine("Generated Bedrock GUI atlas overlays: $guiAtlasCount")
            appendLine("Copied/extracted Bedrock UI assets and JSON: $uiAssetCount")
            appendLine("Skipped/unconverted sound events: ${soundResult.second}")
            appendLine()
            appendLine("Warnings:")
            if (warnings.isEmpty()) appendLine("- No known conversion warnings.")
            else warnings.forEach { appendLine("- $it") }
            appendLine()
            appendLine("This is a best-effort porter. Java and Bedrock resource-pack formats are not fully interchangeable.")
        }.toByteArray(Charsets.UTF_8)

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
                    else -> targetTail
                }
            }
            if (bedrockCategory == "gui" && targetTail == "widgets.png") targetTail = "gui.png"
            if (bedrockCategory == "painting" && targetTail == "paintings_kristoffer_zetterstrand.png") targetTail = "kz.png"
            if (bedrockCategory == "entity" && targetTail == "chest/normal_double.png") targetTail = "chest/double_normal.png"
            val target = if (namespace == "minecraft") {
                "textures/$bedrockCategory/$targetTail"
            } else {
                "textures/$namespace/$bedrockCategory/$targetTail"
            }
            if (bedrock.putIfAbsent(target, bytes) != null) {
                warnings += "Texture path collision at $target; the first file was kept."
            } else {
                converted++
                // Bedrock consumes block-destruction stages from environment.
                if (namespace == "minecraft" && bedrockCategory == "blocks" &&
                    targetTail.matches(Regex("destroy_stage_[0-9]+\\.png"))) {
                    bedrock["textures/environment/$targetTail"] = bytes
                }
            }
        }
        return converted
    }

    private fun copyPortingStuff(archiveBytes: ByteArray?, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>): Int {
        if (archiveBytes == null) {
            warnings += "Porting stuff.zip was not bundled; Bedrock UI definitions and support assets were not copied."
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
                        !path.substringAfterLast('/').equals("Thumbs.db", true) &&
                        !path.substringAfterLast('/').startsWith("._") &&
                        !path.startsWith("__MACOSX/")) {
                        val bytes = zip.readBytesBounded(MAX_UNCOMPRESSED - total)
                        total += bytes.size
                        if (total > MAX_UNCOMPRESSED) error("Porting stuff.zip exceeds the 256 MB extraction safety limit.")
                        bedrock[path] = bytes
                        copied++
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        if (copied == 0) warnings += "Porting stuff.zip was present but contained no usable UI support files."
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
            bedrock[target] = encodePng(crop)
            crop.recycle()
            count++
        }
        if (bitmap.width >= 24 && bitmap.height >= 46) {
            val crop = Bitmap.createBitmap(bitmap, 0, 22, 24, 24)
            bedrock["textures/ui/cell_image_invert.png"] = encodePng(crop)
            crop.recycle()
            count++
        }
        if (bitmap.width > 0 && bitmap.height > 0) {
            val crop = Bitmap.createBitmap(bitmap, 0, 0, 1, 1)
            val png = encodePng(crop)
            bedrock["textures/ui/focus_border_selected.png"] = png
            bedrock["textures/ui/focus_border_white.png"] = png
            crop.recycle()
            count += 2
        }
        bitmap.recycle()
        return count
    }

    /** Converts Java container backgrounds to the canvas dimensions used in the manual port. */
    private fun convertContainerUi(files: Map<String, ByteArray>, root: String, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>): Int {
        val prefix = "${root}assets/minecraft/textures/gui/container/"
        val mappings = listOf(
            Triple("anvil.png", "anvil.png", 176 to 166),
            Triple("beacon.png", "beacon.png", 230 to 219),
            Triple("blast_furnace.png", "blast_furnace.png", 176 to 166),
            Triple("brewing_stand.png", "brewing_stand.png", 176 to 166),
            Triple("cartography_table.png", "cartography_table.png", 176 to 166),
            Triple("crafter.png", "crafter.png", 176 to 166),
            Triple("crafting_table.png", "crafting_table.png", 176 to 166),
            Triple("dispenser.png", "dispenser.png", 176 to 166),
            Triple("enchanting_table.png", "enchanting_table.png", 176 to 166),
            Triple("furnace.png", "furnace.png", 176 to 166),
            Triple("grindstone.png", "grindstone.png", 176 to 166),
            Triple("hopper.png", "hopper.png", 176 to 133),
            Triple("horse.png", "horse.png", 176 to 166),
            Triple("inventory.png", "inventory.png", 176 to 166),
            Triple("shulker_box.png", "shulker_box.png", 176 to 167),
            Triple("smithing.png", "smithing", 176 to 166),
            Triple("smoker.png", "smoker.png", 176 to 166),
            Triple("villager2.png", "villager.png", 276 to 166),
            Triple("generic_54.png", "large_chest.png", 176 to 222)
        )
        val compatibleSources = mapOf(
            "blast_furnace.png" to "furnace.png",
            "smoker.png" to "furnace.png",
            "grindstone.png" to "anvil.png",
            "shulker_box.png" to "generic_54.png",
            "cartography_table.png" to "crafting_table.png",
            "crafter.png" to "crafting_table.png",
            "smithing.png" to "anvil.png"
        )
        var count = 0
        for ((sourceName, targetName, dimensions) in mappings) {
            val directBytes = files[prefix + sourceName]
            val fallbackName = compatibleSources[sourceName]
                ?: if (sourceName == "villager2.png") "villager.png" else null
            val bytes = directBytes ?: fallbackName?.let { files[prefix + it] } ?: continue
            if (directBytes == null && fallbackName != null) {
                warnings += "Container texture $sourceName was unavailable; reused compatible Java texture $fallbackName."
            }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
            val width = dimensions.first
            val height = dimensions.second
            if (bitmap.width < width || bitmap.height < height) {
                warnings += "Container texture $sourceName is smaller than the manual-port canvas $width x $height; it was skipped."
                bitmap.recycle()
                continue
            }
            val crop = Bitmap.createBitmap(bitmap, 0, 0, width, height)
            bedrock["textures/gui/newgui/$targetName"] = encodePng(crop)
            crop.recycle()
            bitmap.recycle()
            count++
        }
        val horseBytes = files[prefix + "horse.png"]
        if (horseBytes != null) {
            val horseBitmap = BitmapFactory.decodeByteArray(horseBytes, 0, horseBytes.size)
            if (horseBitmap != null) {
                if (horseBitmap.width >= 97 && horseBitmap.height >= 137) {
                    val horseChest = Bitmap.createBitmap(horseBitmap, 7, 83, 90, 54)
                    bedrock["textures/gui/newgui/horse_chest.png"] = encodePng(horseChest)
                    horseChest.recycle()
                    count++
                }
                horseBitmap.recycle()
            }
        }
        val genericBytes = files[prefix + "generic_54.png"]
        if (genericBytes != null) {
            val generic = BitmapFactory.decodeByteArray(genericBytes, 0, genericBytes.size)
            if (generic != null) {
                if (generic.width >= 176 && generic.height >= 222) {
                    // Reassemble the 3-row chest canvas exactly as in the manual port:
                    // source rows 0..71, 88..89, 106..107, 124..132 and 140..221.
                    val sourcePixels = IntArray(176 * 222)
                    generic.getPixels(sourcePixels, 0, 176, 0, 0, 176, 222)
                    val targetPixels = IntArray(176 * 167)
                    val segments = arrayOf(
                        intArrayOf(0, 0, 72),
                        intArrayOf(88, 72, 2),
                        intArrayOf(106, 74, 2),
                        intArrayOf(124, 76, 9),
                        intArrayOf(140, 85, 82)
                    )
                    for ((sourceY, targetY, height) in segments) {
                        System.arraycopy(sourcePixels, sourceY * 176, targetPixels, targetY * 176, height * 176)
                    }
                    val smallChest = Bitmap.createBitmap(176, 167, Bitmap.Config.ARGB_8888)
                    smallChest.setPixels(targetPixels, 0, 176, 0, 0, 176, 167)
                    bedrock["textures/gui/newgui/small_chest.png"] = encodePng(smallChest)
                    smallChest.recycle()
                    count++
                } else {
                    warnings += "generic_54.png is too small to create the manual-port small_chest.png and large_chest.png canvases."
                }
                generic.recycle()
            }
        }
        return count
    }

    /** Copies only the bundled Bedrock UI fallback textures. Java-derived assets are applied afterwards and take priority. */
    private fun copyFallbackUiAssets(archiveBytes: ByteArray?, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>): Int {
        if (archiveBytes == null) {
            warnings += "The Bedrock UI fallback archive was not bundled; missing creative UI textures may remain unresolved."
            return 0
        }
        var copied = 0
        var total = 0L
        ZipInputStream(archiveBytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val path = safePath(entry.name)
                    if (path != null && path.startsWith("textures/gui/newgui/") && path.endsWith(".png", true)) {
                        val bytes = zip.readBytesBounded(MAX_UNCOMPRESSED - total)
                        total += bytes.size
                        if (total > MAX_UNCOMPRESSED) error("Bedrock UI fallback archive exceeds the 256 MB extraction safety limit.")
                        if (bedrock.putIfAbsent(path, bytes) == null) copied++
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return copied
    }

    /** Extracts Java 1.8.9 creative-inventory UI sprites into the paths used by the bundled Bedrock UI definitions. */
    private fun convertCreativeInventoryUi(files: Map<String, ByteArray>, root: String, bedrock: MutableMap<String, ByteArray>, warnings: MutableSet<String>): Int {
        val prefix = "${root}assets/minecraft/textures/gui/container/creative_inventory/"
        var count = 0

        fun writeCrop(sourceName: String, x: Int, y: Int, width: Int, height: Int, target: String) {
            val bytes = files[prefix + sourceName] ?: return
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: run {
                warnings += "Could not decode creative-inventory source $sourceName; its Bedrock UI sprite was skipped."
                return
            }
            if (x < 0 || y < 0 || width <= 0 || height <= 0 || bitmap.width < x + width || bitmap.height < y + height) {
                warnings += "Creative-inventory source $sourceName is too small for the verified crop used by $target."
                bitmap.recycle()
                return
            }
            val crop = Bitmap.createBitmap(bitmap, x, y, width, height)
            bedrock[target] = encodePng(crop)
            crop.recycle()
            bitmap.recycle()
            count++
        }

        // Java 1.8.9's creative inventory panel is 195 x 136 inside a 256 x 256 canvas.
        writeCrop("tab_items.png", 0, 0, 195, 136, "textures/gui/newgui/creative_panel.png")
        // One complete 18 x 18 slot from the first row of the Java creative grid.
        writeCrop("tab_items.png", 9, 19, 18, 18, "textures/gui/newgui/creative_slot.png")
        // Search input field and scrollbar track from their actual Java creative screens.
        writeCrop("tab_item_search.png", 80, 0, 96, 18, "textures/gui/newgui/creative_search_field.png")
        writeCrop("tab_items.png", 181, 17, 14, 105, "textures/gui/newgui/creative_track.png")

        val tabsBytes = files[prefix + "tabs.png"]
        if (tabsBytes != null) {
            val tabs = BitmapFactory.decodeByteArray(tabsBytes, 0, tabsBytes.size)
            if (tabs == null) {
                warnings += "Could not decode creative-inventory tabs.png; Bedrock tab fallback textures were retained."
            } else {
                if (tabs.width >= 144 && tabs.height >= 64) {
                    val targetIds = listOf(1, 2, 3, 4, 6, 7)
                    for ((column, targetId) in targetIds.withIndex()) {
                        val normal = Bitmap.createBitmap(tabs, column * 24, 0, 24, 32)
                        bedrock["textures/gui/newgui/creative_tab_$targetId.png"] = encodePng(normal)
                        normal.recycle()
                        val selected = Bitmap.createBitmap(tabs, column * 24, 32, 24, 32)
                        bedrock["textures/gui/newgui/creative_tab_${targetId}_on.png"] = encodePng(selected)
                        selected.recycle()
                        count += 2
                    }
                } else {
                    warnings += "Creative-inventory tabs.png is too small for the expected 24 x 32 tab cells."
                }
                tabs.recycle()
            }
        }
        return count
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
        canvas.drawBitmap(base, 0f, 0f, paint)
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
        val prefix = "${root}assets/minecraft/textures/models/armor/"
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
            "turtle_layer_2.png" to "turtle_2.png"
        )
        var copied = 0
        for ((sourceName, targetName) in mappings) {
            val bytes = files[prefix + sourceName] ?: continue
            if (bedrock.putIfAbsent("textures/models/armor/$targetName", bytes) == null) copied++
            else warnings += "Armor texture collision at $targetName; the first file was kept."
        }

        val leatherBase = files[prefix + "leather_layer_1.png"]
        val leatherOverlay = files[prefix + "leather_layer_1_overlay.png"]
        val leatherLegs = files[prefix + "leather_layer_2.png"]
        if (leatherBase != null || leatherOverlay != null || leatherLegs != null) {
            if (leatherBase != null && leatherOverlay != null) {
                val base = BitmapFactory.decodeByteArray(leatherBase, 0, leatherBase.size)
                val overlay = BitmapFactory.decodeByteArray(leatherOverlay, 0, leatherOverlay.size)
                if (base != null && overlay != null && base.width == overlay.width && base.height == overlay.height) {
                    val merged = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
                    val basePixels = IntArray(base.width * base.height)
                    val overlayPixels = IntArray(overlay.width * overlay.height)
                    base.getPixels(basePixels, 0, base.width, 0, 0, base.width, base.height)
                    overlay.getPixels(overlayPixels, 0, overlay.width, 0, 0, overlay.width, overlay.height)
                    // Bedrock's leather overlay uses alpha=1 as its tint mask, not opaque alpha=255.
                    for (i in basePixels.indices) {
                        val overlayPixel = overlayPixels[i]
                        if ((overlayPixel ushr 24) != 0) {
                            basePixels[i] = (1 shl 24) or (overlayPixel and 0x00ffffff)
                        }
                    }
                    merged.setPixels(basePixels, 0, base.width, 0, 0, base.width, base.height)
                    val tga = encodeTga32(merged)
                    if (bedrock.putIfAbsent("textures/models/armor/leather_1.tga", tga) == null) copied++
                    merged.recycle()
                } else warnings += "Leather armor base/overlay dimensions did not match; leather_1.tga was not generated."
                base?.recycle()
                overlay?.recycle()
            } else if (leatherBase != null) {
                val bitmap = BitmapFactory.decodeByteArray(leatherBase, 0, leatherBase.size)
                if (bitmap != null) {
                    if (bedrock.putIfAbsent("textures/models/armor/leather_1.tga", encodeTga32(bitmap)) == null) copied++
                    bitmap.recycle()
                }
            } else warnings += "Leather armor overlay exists without leather_layer_1.png; leather_1.tga was not generated."
            if (leatherLegs != null) {
                val bitmap = BitmapFactory.decodeByteArray(leatherLegs, 0, leatherLegs.size)
                if (bitmap != null) {
                    if (bedrock.putIfAbsent("textures/models/armor/leather_2.tga", encodeTga32(bitmap)) == null) copied++
                    bitmap.recycle()
                }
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
        if (files.keys.any { it.startsWith("${root}assets/minecraft/mcpatcher/sky/") }) {
            warnings += "MCPatcher sky assets were detected. Their .properties timing/blending rules and cubemap projection are not yet converted; sky conversion remains a follow-up within Advanced Assets."
        }
        return copied
    }

    /**
     * Converts the classic MCPatcher 3x2 sky cross into Bedrock's six
     * overworld cubemap faces. Face placement and flips follow Swim Pack
     * Porter's BuildCubemap algorithm. It intentionally chooses one primary
     * sky image; timed overlays/blending rules need a separate Bedrock design.
     */
    private fun convertSky(
        files: Map<String, ByteArray>,
        root: String,
        bedrock: MutableMap<String, ByteArray>,
        warnings: MutableSet<String>
    ): Int {
        val skyPrefix = "${root}assets/minecraft/mcpatcher/sky/world0/"
        val candidates = listOf("cloud1.png", "cloud2.png", "starfield03.png", "starfield.png", "skybox.png", "skybox2.png")
        val selectedName = candidates.firstOrNull { files.containsKey(skyPrefix + it) }
        if (selectedName == null) {
            if (files.keys.any { it.startsWith("${root}assets/minecraft/mcpatcher/sky/") }) {
                warnings += "MCPatcher sky assets were detected, but no recognized primary 3x2 sky image was found."
            }
            return 0
        }
        val bytes = files[skyPrefix + selectedName] ?: return 0
        val bitmapOptions = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false }
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bitmapOptions)
        if (source == null) {
            warnings += "Could not decode MCPatcher sky image '$selectedName'; cubemap generation was skipped."
            return 0
        }
        val faceWidth = source.width / 3
        val faceHeight = source.height / 2
        if (faceWidth <= 0 || faceHeight <= 0 || faceWidth != faceHeight ||
            source.width != faceWidth * 3 || source.height != faceHeight * 2) {
            source.recycle()
            warnings += "MCPatcher sky image '$selectedName' is not a supported 3x2 square-face cubemap cross."
            return 0
        }

        val x = faceWidth
        val y = faceHeight
        val rects = arrayOf(
            intArrayOf(y * 2, 0, y * 2 + x, y),
            intArrayOf(0, y, x, y * 2),
            intArrayOf(x, y, x * 2, y * 2),
            intArrayOf(y * 2, y, y * 2 + x, y * 2),
            intArrayOf(x, 0, x * 2, y),
            intArrayOf(0, 0, x, y)
        )
        var written = 0
        for (i in 0 until 6) {
            val r = rects[i]
            var face = Bitmap.createBitmap(source, r[0], r[1], r[2] - r[0], r[3] - r[1])
            if (i >= 4) {
                val flip = Matrix().apply { postScale(-1f, -1f) }
                val flipped = Bitmap.createBitmap(face, 0, 0, face.width, face.height, flip, false)
                if (flipped !== face) face.recycle()
                face = flipped
            }
            val output = ByteArrayOutputStream()
            val ok = face.compress(Bitmap.CompressFormat.PNG, 100, output)
            face.recycle()
            if (!ok) {
                source.recycle()
                warnings += "Could not encode generated sky cubemap face $i."
                return written
            }
            bedrock["textures/environment/overworld_cubemap/cubemap_$i.png"] = output.toByteArray()
            written++
        }
        source.recycle()
        if (files.keys.any { it.startsWith(skyPrefix) && it.endsWith(".properties", true) }) {
            warnings += "Generated six cubemap faces from '$selectedName'. Additional MCPatcher sky layers, time schedules, rotation and blend modes are not yet represented in Bedrock."
        }
        return written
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

    private fun createManifest(name: String, sourceVersion: String): String {
        val description = "Best-effort Java resource pack conversion (source pack format: $sourceVersion)"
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
        }.toString(2)
    }
}
