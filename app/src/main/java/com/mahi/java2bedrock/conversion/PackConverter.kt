package com.mahi.java2bedrock.conversion

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Best-effort Java resource-pack to Bedrock resource-pack converter.
 *  This first engine intentionally handles common vanilla texture layouts and reports
 *  features that require semantic conversion rather than pretending they were ported.
 */
object PackConverter {
    private const val MAX_ENTRIES = 20_000
    private const val MAX_UNCOMPRESSED = 256L * 1024L * 1024L

    data class Result(
        val packName: String,
        val sourceVersion: String,
        val convertedTextures: Int,
        val skippedFiles: Int,
        val warnings: List<String>
    )

    fun convert(input: InputStream, output: OutputStream, requestedName: String): Result {
        val files = linkedMapOf<String, ByteArray>()
        var total = 0L
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val safe = safePath(entry.name)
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

        val root = detectRoot(files.keys) ?: error("Could not find assets/<namespace>/ in this ZIP. Is it a Java resource pack?")
        val meta = files["${root}pack.mcmeta"] ?: files["pack.mcmeta"]
        val sourceVersion = detectPackFormat(meta)
        val warnings = mutableListOf<String>()
        if (sourceVersion == "Unknown") warnings += "Could not read pack_format from pack.mcmeta."
        if (root.isNotEmpty()) warnings += "Removed the enclosing folder '${root.removeSuffix("/")}' from the source archive."

        val bedrock = linkedMapOf<String, ByteArray>()
        var textures = 0
        var skipped = 0
        val namespaces = files.keys.filter { it.startsWith("${root}assets/") }
            .mapNotNull { it.removePrefix("${root}assets/").substringBefore('/') }.distinct()
        if (namespaces.any { it != "minecraft" }) warnings += "Custom namespaces detected (${namespaces.filter { it != "minecraft" }.joinToString()}). Their textures are copied where possible, but Java model/namespace semantics are not converted."

        for ((path, bytes) in files) {
            val relative = path.removePrefix(root)
            if (relative == "pack.png") {
                bedrock["pack_icon.png"] = bytes
                continue
            }
            if (!relative.startsWith("assets/")) continue
            val parts = relative.split('/')
            if (parts.size < 4) { skipped++; continue }
            val namespace = parts[1]
            if (parts[2] != "textures") {
                if (relative.endsWith(".mcmeta") || relative.endsWith(".json") || relative.endsWith(".properties")) {
                    if (relative.contains("models/") || relative.contains("blockstates/") || relative.contains("shaders/")) {
                        skipped++
                    }
                }
                continue
            }
            val texturePath = parts.drop(3).joinToString("/")
            if (!texturePath.endsWith(".png", true)) { skipped++; continue }
            val category = parts.getOrNull(3) ?: ""
            val tail = parts.drop(4).joinToString("/")
            val bedrockCategory = when (category) {
                "block" -> "blocks"
                "item" -> "items"
                "entity" -> "entity"
                "environment" -> "environment"
                "particle" -> "particle"
                "gui" -> "gui"
                "map" -> "map"
                "painting" -> "painting"
                "colormap" -> "colormap"
                else -> category
            }
            val target = if (namespace == "minecraft") {
                "textures/$bedrockCategory/${if (tail.isBlank()) texturePath.substringAfterLast('/') else tail}"
            } else {
                "textures/$namespace/$bedrockCategory/${if (tail.isBlank()) texturePath.substringAfterLast('/') else tail}"
            }
            bedrock[target] = bytes
            textures++
            val mcmetaPath = "$path.mcmeta"
            if (files.containsKey(mcmetaPath)) {
                warnings += "Animated texture metadata found for ${path.substringAfterLast('/')}; animation conversion is not yet enabled in this build."
            }
        }

        if (textures == 0) warnings += "No PNG textures were found in a recognized Java assets/<namespace>/textures directory."
        if (files.keys.any { it.contains("models/") || it.contains("blockstates/") }) warnings += "Java block/item models and blockstates need Bedrock geometry/render-controller equivalents; they were not converted."
        if (files.keys.any { it.contains("sounds/") }) warnings += "Java sound assets and sounds.json were not converted to Bedrock sound definitions."
        if (files.keys.any { it.contains("optifine/") || it.contains("citresewn/") }) warnings += "OptiFine/CIT features are not directly supported by this converter."

        val packName = requestedName.trim().ifBlank { "Converted Java Pack" }.take(64)
        bedrock["manifest.json"] = createManifest(packName, sourceVersion).toByteArray(Charsets.UTF_8)
        bedrock["conversion_report.txt"] = buildString {
            appendLine("Java2Bedrock Porter 0.1.0")
            appendLine("Source pack format: $sourceVersion")
            appendLine("Converted PNG textures: $textures")
            appendLine("Skipped/unconverted files: $skipped")
            appendLine("\nWarnings:")
            if (warnings.isEmpty()) appendLine("- No known conversion warnings.")
            else warnings.distinct().forEach { appendLine("- $it") }
            appendLine("\nThis is a best-effort texture porter, not a complete Java pack emulator.")
        }.toByteArray(Charsets.UTF_8)

        ZipOutputStream(output).use { out ->
            bedrock.forEach { (name, bytes) ->
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        return Result(packName, sourceVersion, textures, skipped, warnings.distinct())
    }

    private fun safePath(raw: String): String? {
        val normalized = raw.replace('\\', '/')
        if (normalized.startsWith('/') || normalized.split('/').any { it == ".." }) return null
        return normalized.removePrefix("./")
    }

    private fun InputStream.readBytesBounded(remaining: Long): ByteArray {
        if (remaining <= 0) error("Pack exceeds the 256 MB extraction safety limit.")
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var count: Int
        while (read(buffer).also { count = it } != -1) {
            if (out.size().toLong() + count > remaining) error("Pack exceeds the 256 MB extraction safety limit.")
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun detectRoot(paths: Set<String>): String? {
        if (paths.any { it.startsWith("assets/") }) return ""
        val candidates = paths.mapNotNull { path ->
            val index = path.indexOf("assets/")
            if (index >= 0) path.substring(0, index) else null
        }
        return candidates.firstOrNull()
    }

    private fun detectPackFormat(meta: ByteArray?): String {
        if (meta == null) return "Unknown"
        return runCatching {
            val root = JSONObject(meta.toString(Charsets.UTF_8))
            root.optJSONObject("pack")?.opt("pack_format")?.toString() ?: "Unknown"
        }.getOrDefault("Unknown")
    }

    private fun createManifest(name: String, sourceVersion: String): String {
        val headerUuid = UUID.randomUUID().toString()
        val moduleUuid = UUID.randomUUID().toString()
        val description = "Best-effort Java resource pack conversion (source pack format: $sourceVersion)"
        return JSONObject().apply {
            put("format_version", 2)
            put("header", JSONObject().apply {
                put("name", name)
                put("description", description)
                put("uuid", headerUuid)
                put("version", JSONArray(listOf(1, 0, 0)))
                put("min_engine_version", JSONArray(listOf(1, 20, 0)))
            })
            put("modules", JSONArray().put(JSONObject().apply {
                put("type", "resources")
                put("uuid", moduleUuid)
                put("version", JSONArray(listOf(1, 0, 0)))
                put("description", description)
            }))
        }.toString(2)
    }
}
