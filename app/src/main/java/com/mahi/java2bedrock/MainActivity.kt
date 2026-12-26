package com.mahi.java2bedrock

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
        var sourceUri by remember { mutableStateOf<Uri?>(null) }
        var sourceLabel by remember { mutableStateOf("No Java pack selected") }
        var packName by remember { mutableStateOf("Converted Java Pack") }
        var busy by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf("Choose a Java Edition resource-pack ZIP to begin.") }
        var details by remember { mutableStateOf<List<String>>(emptyList()) }
        var resultSummary by remember { mutableStateOf("") }

        val openPack = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                sourceUri = uri
                sourceLabel = uri.lastPathSegment?.substringAfterLast('/') ?: "Selected ZIP pack"
                status = "Pack selected. Ready to convert."
                details = emptyList()
                resultSummary = ""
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
                                val portingUi = assets.open("Porting stuff.zip").use { it.readBytes() }
                                val containerFallback = runCatching {
                                    assets.open("container_fallback.zip").use { it.readBytes() }
                                }.getOrNull()
                                val vanillaUiFallback = runCatching {
                                    assets.open("vanilla_ui_fallback.zip").use { it.readBytes() }
                                }.getOrNull()
                                PackConverter.convert(source, destination, packName, guiBase, portingUi, containerFallback, vanillaUiFallback)
                            } }
                        }
                        resultSummary = "${result.convertedTextures} textures · ${result.convertedFonts} font images · ${result.convertedSkyFaces} sky faces · ${result.convertedArmorTextures} wearable armor textures · ${result.convertedUiAtlases} GUI atlases · ${result.convertedUiAssets} UI assets · ${result.convertedSounds} sounds · ${result.convertedLanguages} language files · ${result.convertedMiscAssets} misc assets · Java format ${result.sourceVersion}"
                        details = result.warnings
                        status = "Conversion finished. Your .mcpack is ready to import into Minecraft."
                    } catch (e: Exception) {
                        status = "Conversion failed [${e.javaClass.simpleName}]: ${e.message ?: e.toString()}"
                        details = e.stackTrace.take(12).map { "at $it" }
                    } finally { busy = false }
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
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("JAVA2BEDROCK", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        Text("Resource Pack Porter", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                        Text("Convert Java texture packs into Bedrock .mcpack files.", color = MaterialTheme.colorScheme.secondary)
                    }
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("SOURCE PACK", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            Text(sourceLabel)
                            OutlinedButton(onClick = { openPack.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }, modifier = Modifier.fillMaxWidth(), enabled = !busy) {
                                Text("Choose Java ZIP")
                            }
                            OutlinedTextField(value = packName, onValueChange = { packName = it }, label = { Text("Bedrock pack name") }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy)
                            Button(
                                onClick = { savePack.launch("${packName.trim().ifBlank { "Converted_Pack" }.replace(Regex("[^A-Za-z0-9_-]"), "_")}.mcpack") },
                                modifier = Modifier.fillMaxWidth(), enabled = sourceUri != null && !busy
                            ) { Text("Convert to .MCPACK") }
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
                                Text("• $warning", color = Color(0xFFFFD28A), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("CURRENT ENGINE LIMITATIONS", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            Text("Current support: common PNG textures, legacy texture-name fixes (fire, chest, painting and GUI widgets), Java PNG font atlases copied into Bedrock font/, block-destruction textures, MCPatcher colormaps, title panorama images, OGG sounds with basic sound definitions, and Java JSON language files converted to Bedrock .lang. Additional MCPatcher sky layers and schedules, some advanced Bedrock UI screen templates and button mappings, font-provider definitions, models, blockstates, shaders, OptiFine/CIT and animation metadata are not converted yet.", style = MaterialTheme.typography.bodySmall)
                            Text("All processing is offline. ZIP extraction is limited to 256 MB and rejects unsafe archive paths.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Java2Bedrock Porter · Development build 0.2.5", color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
