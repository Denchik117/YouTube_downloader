package app.ytdl.downloader

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val sharedUrl = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        handleIntent(intent)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFFEF5350),
                    onPrimary = Color.White,
                    background = Color(0xFF101114),
                    surface = Color(0xFF101114),
                    surfaceVariant = Color(0xFF1C1E24),
                    secondaryContainer = Color(0xFF4A2224),
                    onSecondaryContainer = Color.White,
                ),
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    MainScreen(sharedUrl.value) { sharedUrl.value = null }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            extractUrl(intent.getStringExtra(Intent.EXTRA_TEXT))?.let { sharedUrl.value = it }
        }
    }
}

private val URL_REGEX = Regex("""https?://[^\s]+""")
private fun extractUrl(text: String?): String? = text?.let { URL_REGEX.find(it)?.value }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(sharedUrl: String?, onSharedConsumed: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by Downloader.state.collectAsStateWithLifecycle()

    var url by rememberSaveable { mutableStateOf("") }
    var audio by rememberSaveable { mutableStateOf(false) }
    var qualityIdx by rememberSaveable { mutableStateOf(0) }
    var updateMsg by rememberSaveable { mutableStateOf("") }
    var updating by rememberSaveable { mutableStateOf(false) }

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    LaunchedEffect(sharedUrl) {
        if (sharedUrl != null) { url = sharedUrl; Downloader.reset(); onSharedConsumed() }
    }

    val valid = URL_REGEX.matches(url.trim())

    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("YT Downloader", style = MaterialTheme.typography.headlineMedium)
        Text("Вставьте ссылку или отправьте её из YouTube через «Поделиться».", style = MaterialTheme.typography.bodyMedium, color = Color(0xFFB0B3BA))

        OutlinedTextField(
            value = url,
            onValueChange = { url = it; Downloader.reset() },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Ссылка") },
            singleLine = true,
            enabled = !state.busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            trailingIcon = {
                if (url.isNotEmpty()) {
                    IconButton(onClick = { url = ""; Downloader.reset() }, enabled = !state.busy) { Icon(Icons.Default.Close, "Очистить") }
                } else {
                    IconButton(onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()
                        extractUrl(text)?.let { url = it }
                    }) { Icon(Icons.Default.ContentPaste, "Вставить") }
                }
            },
        )

        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            SegmentedButton(selected = !audio, onClick = { audio = false; Downloader.reset() }, enabled = !state.busy, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("Видео (mp4)") }
            SegmentedButton(selected = audio, onClick = { audio = true; Downloader.reset() }, enabled = !state.busy, shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("Звук (mp3)") }
        }

        if (!audio) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                Quality.entries.forEachIndexed { i, q ->
                    FilterChip(selected = qualityIdx == i, onClick = { qualityIdx = i }, enabled = !state.busy, label = { Text(q.label, maxLines = 1, softWrap = false) })
                }
            }
        }

        if (state.busy) {
            OutlinedButton(onClick = { Downloader.cancel() }, modifier = Modifier.fillMaxWidth().size(height = 52.dp, width = 0.dp)) { Text("Отмена") }
        } else {
            Button(
                onClick = {
                    Downloader.reset()
                    DownloadService.start(ctx, url.trim(), audio, Quality.entries[qualityIdx])
                },
                enabled = valid && state.engineReady,
                modifier = Modifier.fillMaxWidth().size(height = 52.dp, width = 0.dp),
                colors = ButtonDefaults.buttonColors(),
            ) {
                Icon(Icons.Default.Download, null)
                Text("  Скачать", style = MaterialTheme.typography.titleMedium)
            }
        }

        if (!state.engineReady) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(state.engineStatus.ifBlank { "Подготовка движка…" }, color = Color(0xFFB0B3BA))
            }
        }

        if (state.phase != Phase.Idle || state.message.isNotBlank()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (state.title.isNotBlank()) Text(state.title, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    when (state.phase) {
                        Phase.Fetching, Phase.Saving -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Phase.Processing -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Phase.Downloading -> LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                        Phase.Done -> LinearProgressIndicator(progress = { 1f }, modifier = Modifier.fillMaxWidth())
                        else -> {}
                    }
                    val extra = if (state.phase == Phase.Downloading) {
                        val pct = (state.progress * 100).toInt()
                        val eta = if (state.etaSeconds >= 0) " · осталось ${formatEta(state.etaSeconds)}" else ""
                        "$pct%$eta"
                    } else ""
                    val color = if (state.phase == Phase.Error) MaterialTheme.colorScheme.error else Color(0xFFB0B3BA)
                    Text(listOf(state.message, extra).filter { it.isNotBlank() }.joinToString("\n"), color = color)
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text(if (state.ytdlpVersion.isBlank()) "yt-dlp: —" else "yt-dlp ${state.ytdlpVersion}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF8A8D94))
                if (updateMsg.isNotBlank()) Text(updateMsg, style = MaterialTheme.typography.bodySmall, color = Color(0xFF8A8D94))
            }
            TextButton(
                enabled = !state.busy && !updating && state.engineReady,
                onClick = {
                    updating = true; updateMsg = "Обновляю…"
                    scope.launch {
                        updateMsg = try { Downloader.updateEngine(ctx) } catch (e: Exception) { "Не удалось обновить: ${e.message}" }
                        updating = false
                    }
                },
            ) { Text("Обновить yt-dlp") }
        }
    }
}

private fun formatEta(sec: Long): String = if (sec >= 60) "${sec / 60} мин ${sec % 60} с" else "$sec с"
