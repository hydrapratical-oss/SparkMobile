package com.spark.mobile

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF00E5FF))) {
                SparkMobileScreen()
            }
        }
    }
}

@Composable
fun SparkMobileScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val logs = remember { mutableStateListOf("SPARK // MOBILE ready. Load a .gguf model to go 100% offline.") }
    var input by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("FLASH") } // CHAT, FLASH, PRO
    var modelLabel by remember { mutableStateOf(OfflineBrain.loadedModelName ?: "No GGUF loaded") }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val modelDir = File(ctx.filesDir, "models").apply { mkdirs() }
        val existing = modelDir.listFiles()?.firstOrNull { it.extension.equals("gguf", ignoreCase = true) }
        if (existing != null && OfflineBrain.loadedModelName == null) {
            logs += "[BOOT] Loading ${existing.name}..."
            OfflineBrain.loadModel(existing)
                .onSuccess {
                    modelLabel = it
                    logs += "[READY] Offline engine active: $it"
                }
                .onFailure { logs += "[ERR] ${it.message}" }
        }
    }

    val pickModel = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            logs += "[MODEL] Importing GGUF into app storage..."
            val dest = withContext(Dispatchers.IO) {
                val dir = File(ctx.filesDir, "models").apply { mkdirs() }
                val outFile = File(dir, "spark_offline.gguf")
                ctx.contentResolver.openInputStream(uri)?.use { inp ->
                    outFile.outputStream().use { out -> inp.copyTo(out) }
                }
                outFile
            }
            OfflineBrain.loadModel(dest)
                .onSuccess {
                    modelLabel = it
                    logs += "[READY] Loaded offline GGUF ($it)"
                }
                .onFailure { logs += "[ERR] Load failed: ${it.message}" }
            busy = false
        }
    }

    val voiceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!spoken.isNullOrBlank()) input = spoken
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF060B14))
            .padding(12.dp)
    ) {
        Text("SPARK // MOBILE (OFFLINE)", color = Color(0xFF00E5FF), style = MaterialTheme.typography.titleMedium)
        val a11yOn = SparkAccessibilityService.instance != null
        Text(
            "Model: $modelLabel  |  A11y: ${if (a11yOn) "ON" else "OFF"}",
            color = Color(0xFF90A4AE),
            style = MaterialTheme.typography.bodySmall
        )
        Spacer(Modifier.height(8.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = { pickModel.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Load GGUF") }
            OutlinedButton(onClick = {
                ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("A11y") }
            Button(
                onClick = { SparkAgentLoop.stopRequested = true; logs += "[STOP] Abort requested." },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F))
            ) { Text("STOP") }
        }
        Spacer(Modifier.height(6.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("CHAT", "FLASH", "PRO").forEach { m ->
                FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m) })
            }
        }
        Spacer(Modifier.height(8.dp))

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF0D1524))
                .padding(8.dp)
        ) {
            items(logs) { line ->
                Text(line, color = Color(0xFFE0F7FA), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
            }
        }
        Spacer(Modifier.height(8.dp))

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Ask Spark or give phone task...") },
                singleLine = true
            )
            OutlinedButton(onClick = {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                }
                voiceLauncher.launch(intent)
            }) { Text("Mic") }
            Button(
                enabled = !busy && input.isNotBlank(),
                onClick = {
                    val cmd = input.trim()
                    input = ""
                    logs += "YOU [$mode]: $cmd"
                    scope.launch {
                        busy = true
                        val reply = runCatching {
                            when (mode) {
                                "CHAT" -> OfflineBrain.chat("You are Spark Mobile, an offline AI assistant.", cmd)
                                "FLASH" -> SparkAgentLoop.runTask(cmd, proMode = false) { logs += it }
                                else -> SparkAgentLoop.runTask(cmd, proMode = true) { logs += it }
                            }
                        }.getOrElse { "[ERR] ${it.message}" }
                        logs += "SPARK: $reply"
                        busy = false
                    }
                }
            ) { Text(if (busy) "..." else "Go") }
        }
    }
}
