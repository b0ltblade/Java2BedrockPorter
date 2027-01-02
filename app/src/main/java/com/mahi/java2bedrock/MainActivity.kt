package com.mahi.java2bedrock

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mahi.java2bedrock.conversion.PackConverter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { PorterScreen() }
    }

    @androidx.compose.runtime.Composable
    private fun PorterScreen() {
        val scope = rememberCoroutineScope()
        val preferences = remember { getSharedPreferences("porter_settings", MODE_PRIVATE) }
        var sourceUri by remember { mutableStateOf<Uri?>(null) }
        var sourceLabel by remember { mutableStateOf("No Java pack selected") }
        var javaPackName by remember { mutableStateOf("Java Resource Pack") }
        var busy by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf("Choose a Java Edition resource-pack ZIP to begin.") }
        var details by remember { mutableStateOf<List<String>>(emptyList()) }
        var resultSummary by remember { mutableStateOf("") }
        var screen by remember { mutableStateOf("home") }
        var skyMode by remember { mutableStateOf(when (preferences.getString("sky_mode", "daynight")) { "noon" -> "day"; "midnight" -> "night"; "both", "all" -> "daynight"; "day", "night", "daynight", "ask" -> preferences.getString("sky_mode", "daynight")!!; else -> "daynight" }) }
        var blockAnimationEnabled by remember { mutableStateOf(preferences.getBoolean("block_animation", true)) }
        var inventoryLayout by remember { mutableStateOf(preferences.getString("inventory_layout", "bedrock") ?: "bedrock") }
        var fixMenuButtonText by remember { mutableStateOf(preferences.getBoolean("fix_menu_button_text", false)) }
        var addNetheriteArmor by remember { mutableStateOf(preferences.getBoolean("add_netherite_armor", false)) }
        var skyPromptType by remember { mutableStateOf("") }
        var detectedSky by remember { mutableStateOf(PackConverter.SkyAvailability(false, false)) }
        var activeSkyChoice by remember { mutableStateOf("both") }
        var promptMessage by remember { mutableStateOf("") }

        val openPack = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                val displayName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: Uri.decode(uri.lastPathSegment ?: "Java Resource Pack").substringAfterLast(':')
                if (displayName.endsWith(".zip", ignoreCase = true)) {
                    sourceUri = uri
                    sourceLabel = displayName
                    javaPackName = displayName.dropLast(4).ifBlank { "Java Resource Pack" }
                    status = "Pack selected. Ready to convert."
                    details = emptyList()
                    resultSummary = ""
                } else {
                    sourceUri = null
                    sourceLabel = "No Java pack selected"
                    javaPackName = "Java Resource Pack"
                    resultSummary = ""
                    details = emptyList()
                    status = "Please choose a .zip Java resource pack. .mcpack files cannot be used as source packs."
                }
            }
        }

        val savePack = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { outputUri ->
            val inputUri = sourceUri
            if (outputUri != null && inputUri != null) {
                busy = true
                status = "Converting textures and building Bedrock pack…"
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            val input = contentResolver.openInputStream(inputUri) ?: error("Unable to read selected file.")
                            val output = contentResolver.openOutputStream(outputUri, "w") ?: error("Unable to create output file.")
                            input.use { source -> output.use { destination ->
                                val guiBase = assets.open("gui.png").use { it.readBytes() }
                                val portingUi = assets.open("Porting_resources.zip").use { it.readBytes() }
                                val javaLayoutResources = assets.open("java layout resources.zip").use { it.readBytes() }
                                val bedrockUiTextGlobals = assets.open("ui/_global_variables.json").use { it.readBytes() }
                                val javaUiTextGlobals = assets.open("ui/java_text_globals.json").use { it.readBytes() }
                                PackConverter.convert(source, destination, javaPackName, guiBase, portingUi, activeSkyChoice, blockAnimationEnabled, inventoryLayout, javaLayoutResources, fixMenuButtonText, bedrockUiTextGlobals, javaUiTextGlobals, addNetheriteArmor)
                            } }
                        }
                        resultSummary = result.convertedTextures.toString() + " textures · " + result.convertedFonts + " font images · " + result.convertedSkyFaces + " sky faces · " + result.convertedArmorTextures + " armor/tool textures · " + result.convertedUiAtlases + " GUI atlases · " + result.convertedUiAssets + " UI assets · " + result.convertedSounds + " sounds · " + result.convertedLanguages + " language files · " + result.convertedMiscAssets + " misc assets · Java format " + result.sourceVersion
                        details = result.warnings
                        status = "Conversion finished. Your .mcpack is ready to import into Minecraft."
                    } catch (e: Exception) {
                        status = "Conversion failed [" + e.javaClass.simpleName + "]: " + (e.message ?: e.toString())
                        details = e.stackTrace.take(12).map { "at " + it }
                    } finally { busy = false }
                }
            }
        }

        fun launchSave(choice: String) {
            activeSkyChoice = choice
            val fileName = javaPackName
                .replace(Regex("§."), "")
                .replace(Regex("[^\\p{L}\\p{N} _\\-\\[\\]]"), "")
                .trim()
                .replace(Regex("\\s+"), " ")
                .ifBlank { "Java Resource Pack" }
            skyPromptType = ""
            savePack.launch(fileName + " [Bedrock].mcpack")
        }

        fun beginConversion() {
            val uri = sourceUri ?: return
            scope.launch {
                busy = true
                status = "Checking Java sky textures…"
                try {
                    val availability = withContext(Dispatchers.IO) {
                        val input = contentResolver.openInputStream(uri) ?: error("Unable to read selected file.")
                        input.use { PackConverter.detectSkyAvailability(it) }
                    }
                    detectedSky = availability
                    val anySky = availability.any
                    if (!anySky) {
                        launchSave("none")
                    } else if (skyMode == "ask") {
                        when {
                            availability.day && availability.night -> { promptMessage = "Which sky would you like to port?"; skyPromptType = "choose" }
                            availability.day -> { promptMessage = "Only Day sky detected. Do you want to port it?"; activeSkyChoice = "day"; skyPromptType = "yesno" }
                            else -> { promptMessage = "Only Night sky detected. Do you want to port it?"; activeSkyChoice = "night"; skyPromptType = "yesno" }
                        }
                    } else {
                        val requestedAvailable = when (skyMode) {
                            "day" -> availability.day
                            "night" -> availability.night
                            "daynight" -> availability.day && availability.night
                            else -> availability.any
                        }
                        if (!requestedAvailable) {
                            activeSkyChoice = when { availability.day && availability.night -> "daynight"; availability.day -> "day"; availability.night -> "night"; else -> "none" }
                            promptMessage = "The selected sky option is not fully available. Do you want to port the available sky instead?"
                            skyPromptType = "yesno"
                        } else launchSave(skyMode)
                    }
                } catch (e: Exception) {
                    status = "Could not inspect Java sky files: " + (e.message ?: e.toString())
                    busy = false
                } finally {
                    busy = false
                }
            }
        }

        MaterialTheme(colorScheme = darkColorScheme(
            primary = Color(0xFF79E0A8), onPrimary = Color(0xFF062014),
            background = Color(0xFF101812), surface = Color(0xFF1B2920),
            onBackground = Color(0xFFEAF5EC), onSurface = Color(0xFFEAF5EC),
            secondary = Color(0xFFB6DCC4)
        )) {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        if (screen == "home") {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.weight(1f)) {
                                Text("JAVA2BEDROCK", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                Text("Resource Pack Porter", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                            }
                            IconButton(onClick = { screen = "settings" }, enabled = !busy) {
                                Icon(Icons.Filled.Settings, contentDescription = "Settings", tint = MaterialTheme.colorScheme.primary)
                            }
                        } else {
                            IconButton(onClick = { screen = if (screen == "customization") "settings" else "home" }) {
                                Icon(Icons.Filled.ArrowBack, contentDescription = "Back")
                            }
                            Text(if (screen == "settings") "Settings" else "Customization", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(1.dp))
                        }
                    }

                    if (screen == "home") {
                        Text("Convert Java texture packs into Bedrock .mcpack files.", color = MaterialTheme.colorScheme.secondary)
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("SOURCE PACK", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                Text(sourceLabel)
                                OutlinedButton(onClick = { openPack.launch(arrayOf("application/zip", "application/x-zip-compressed")) }, modifier = Modifier.fillMaxWidth(), enabled = !busy) {
                                    Text("Choose Java ZIP")
                                }
                                Text("Bedrock pack name and description will be taken from the Java pack.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                Button(onClick = { beginConversion() }, modifier = Modifier.fillMaxWidth(), enabled = sourceUri != null && !busy) {
                                    Text("Convert to .MCPACK")
                                }
                            }
                        }
                        if (busy) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator()
                            Text("Working locally on your device…")
                        }
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("CONVERSION STATUS", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                Text(status)
                                if (resultSummary.isNotBlank()) Text(resultSummary, fontWeight = FontWeight.SemiBold)
                                details.forEach { warning ->
                                    Text("• " + warning, color = Color(0xFFFFD28A), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("CURRENT ENGINE LIMITATIONS", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                Text("Sky conversion evaluates numbered OptiFine sky layers at daytime and midnight, including fade timing and supported blend modes, then exports the selected snapshots as Bedrock cubemaps. Time-based 3D rotation and world-location conditions are reported as limitations.", style = MaterialTheme.typography.bodySmall)
                                Text("All processing is offline. ZIP extraction is limited to 256 MB and rejects unsafe archive paths.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                            }
                        }
                        Text("Java2Bedrock Porter · Development build 0.2.49", color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.labelSmall)
                    } else if (screen == "settings") {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("CUSTOMIZATION", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                Text("Customize your ports.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                OutlinedButton(onClick = { screen = "customization" }, modifier = Modifier.fillMaxWidth()) {
                                    Text("Customization")
                                }
                            }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("SKY CONVERSION", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                    Text("What skies to port", fontWeight = FontWeight.SemiBold)
                                    Text("Choose which Java sky snapshots should be converted into Bedrock cubemaps.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF26342B)).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                        listOf("day" to "DAY", "night" to "NIGHT").forEach { (value, label) ->
                                            Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (skyMode == value) Color(0xFF19C900) else Color.Transparent).clickable { skyMode = value; preferences.edit().putString("sky_mode", value).apply() }.padding(vertical = 13.dp), contentAlignment = Alignment.Center) {
                                                Text(label, color = if (skyMode == value) Color(0xFF071407) else Color(0xFFB8C6BC), fontWeight = FontWeight.Bold)
                                            }
                                        }
                                    }
                                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF26342B)).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                        listOf("daynight" to "DAY & NIGHT", "ask" to "ASK EVERY TIME").forEach { (value, label) ->
                                            Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (skyMode == value) Color(0xFF19C900) else Color.Transparent).clickable { skyMode = value; preferences.edit().putString("sky_mode", value).apply() }.padding(vertical = 13.dp), contentAlignment = Alignment.Center) {
                                                Text(label, color = if (skyMode == value) Color(0xFF071407) else Color(0xFFB8C6BC), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                    }
                                    Text("Day & Night exports both snapshots. Ask every time lets you choose Day, Night or both during conversion.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                }
                            }
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("ANIMATION", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                    Text("Block animation", fontWeight = FontWeight.SemiBold)
                                    Text("When OFF, non-vanilla animated block textures are frozen on their first frame. Vanilla animations such as fire, water and lava remain animated.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF26342B)).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                        listOf(false to "OFF", true to "ON").forEach { (value, label) ->
                                            Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (blockAnimationEnabled == value) Color(0xFF19C900) else Color.Transparent).clickable { blockAnimationEnabled = value; preferences.edit().putBoolean("block_animation", value).apply() }.padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                                                Text(label, color = if (blockAnimationEnabled == value) Color(0xFF071407) else Color(0xFFB8C6BC), fontWeight = FontWeight.Bold)
                                            }
                                        }
                                    }
                                }
                            }
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("INVENTORY", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                    Text("Inventory layout", fontWeight = FontWeight.SemiBold)
                                    Text("Choose how container screens such as chests, furnaces and crafting tables are ported.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF26342B)).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                        listOf("bedrock" to "BEDROCK", "java" to "JAVA").forEach { (value, label) ->
                                            Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (inventoryLayout == value) Color(0xFF19C900) else Color.Transparent).clickable { inventoryLayout = value; preferences.edit().putString("inventory_layout", value).apply() }.padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                                                Text(label, color = if (inventoryLayout == value) Color(0xFF071407) else Color(0xFFB8C6BC), fontWeight = FontWeight.Bold)
                                            }
                                        }
                                    }
                                    Text(if (inventoryLayout == "bedrock") "Uses the current Bedrock-native container layout." else "Uses the bundled Java layout resources for Java-style container screens.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                }
                            }
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("ARMOR & TOOLS", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                    Text("Add netherite armor", fontWeight = FontWeight.SemiBold)
                                    Text("Creates netherite-colored armor and tool textures from this pack's diamond textures when matching netherite textures are missing. The pack's original pixel details and transparency are preserved.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF26342B)).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                        listOf(false to "NO", true to "YES").forEach { (value, label) ->
                                            Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (addNetheriteArmor == value) Color(0xFF19C900) else Color.Transparent).clickable { addNetheriteArmor = value; preferences.edit().putBoolean("add_netherite_armor", value).apply() }.padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                                                Text(label, color = if (addNetheriteArmor == value) Color(0xFF071407) else Color(0xFFB8C6BC), fontWeight = FontWeight.Bold)
                                            }
                                        }
                                    }
                                }
                            }
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("MENU", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                    Text("Fix Menu Button Text", fontWeight = FontWeight.SemiBold)
                                    Text("Makes text on menu buttons such as Play, Resume and Settings white for better readability. It does not recolor button backgrounds or ordinary menu labels.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF26342B)).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                        listOf(false to "NO", true to "YES").forEach { (value, label) ->
                                            Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (fixMenuButtonText == value) Color(0xFF19C900) else Color.Transparent).clickable { fixMenuButtonText = value; preferences.edit().putBoolean("fix_menu_button_text", value).apply() }.padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                                                Text(label, color = if (fixMenuButtonText == value) Color(0xFF071407) else Color(0xFFB8C6BC), fontWeight = FontWeight.Bold)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (skyPromptType.isNotEmpty()) {
            val choose = skyPromptType == "choose"
            AlertDialog(
                onDismissRequest = { skyPromptType = "" },
                title = { Text(if (choose) "Choose sky to port" else "Sky detected") },
                text = { Text(promptMessage) },
                confirmButton = {
                    if (choose) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = { launchSave("day") }, enabled = detectedSky.day) { Text("Day") }
                                TextButton(onClick = { launchSave("night") }, enabled = detectedSky.night) { Text("Night") }
                            }
                            TextButton(onClick = { launchSave("daynight") }, enabled = detectedSky.day && detectedSky.night) { Text("Day & Night") }
                        }
                    } else TextButton(onClick = { launchSave(activeSkyChoice) }) { Text("Yes") }
                },
                dismissButton = {
                    TextButton(onClick = { if (choose) skyPromptType = "" else launchSave("none") }) { Text(if (choose) "Cancel" else "No") }
                }
            )
        }
    }
}
