package com.youdub.ai

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import com.youdub.ai.data.OfflineTranslator
import com.youdub.ai.data.SecureSettings
import com.youdub.ai.network.NvidiaClient
import com.youdub.ai.worker.DubWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import java.net.HttpURLConnection
import java.io.File

private val Ink = Color(0xFF090A0E)
private val Panel = Color(0xFF15171D)
private val Panel2 = Color(0xFF1E2129)
private val Lime = Color(0xFFB7F36B)
private val Muted = Color(0xFF9AA0AA)
private val White = Color(0xFFF3F4F5)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); setContent { YouDubTheme { YouDubRoot() } } }
}

@Composable private fun YouDubTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Lime, onPrimary = Ink, background = Ink, surface = Panel, onSurface = White, secondary = Lime, error = Color(0xFFFF7979)), content = content)
}

private enum class Tab(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Home("Home", Icons.Default.Home), Downloads("Downloads", Icons.Default.Download), Models("Offline", Icons.Default.CloudDownload), History("History", Icons.Default.History), Settings("Settings", Icons.Default.Settings)
}

@Composable private fun YouDubRoot() {
    val context = LocalContext.current
    val app = context.applicationContext as YouDubApp
    var tab by remember { mutableStateOf(Tab.Home) }
    val jobs by app.database.jobs().observeAll().collectAsState(initial = emptyList())
    var selectedUri by remember { mutableStateOf<Uri?>(null) }
    var selectedTitle by remember { mutableStateOf("") }
    var videoToPlay by remember { mutableStateOf<Uri?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }; selectedUri = uri; selectedTitle = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "Imported video"; tab = Tab.Home }
    }
    Scaffold(containerColor = Ink, bottomBar = {
        if (videoToPlay == null) NavigationBar(containerColor = Ink, tonalElevation = 0.dp) {
            Tab.entries.forEach { item -> NavigationBarItem(selected = tab == item, onClick = { tab = item }, icon = { Icon(item.icon, item.label) }, label = { Text(item.label, fontSize = 10.sp) }, colors = NavigationBarItemDefaults.colors(selectedIconColor = Lime, selectedTextColor = Lime, unselectedIconColor = Muted, unselectedTextColor = Muted, indicatorColor = Panel2)) }
        }
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (videoToPlay != null) PlayerScreen(videoToPlay!!, onBack = { videoToPlay = null })
            else when (tab) {
                Tab.Home -> HomeScreen(jobs, selectedUri, selectedTitle, onImport = { launcher.launch(arrayOf("video/*")) }, onTarget = { target = it }, onStart = { uri, title, target -> startDub(context, uri, title, target) }, onPlay = { videoToPlay = it }, onNavigate = { tab = it })
                Tab.Downloads -> DownloadsScreen(jobs, onImport = { launcher.launch(arrayOf("video/*")) }, onPlay = { videoToPlay = it }, onDownload = { url, name -> enqueueDirectDownload(context, url, name) })
                Tab.Models -> OfflineModelsScreen()
                Tab.History -> HistoryScreen(jobs, onPlay = { videoToPlay = it })
                Tab.Settings -> SettingsScreen()
            }
        }
    }
}

private var target: String
    get() = "Spanish"
    set(value) { currentTarget = value }
private var currentTarget = "Spanish"

private fun startDub(context: Context, uri: Uri, title: String, language: String) {
    val request = DubWorker.request(uri.toString(), title, language)
    val key = java.security.MessageDigest.getInstance("SHA-256").digest("${uri}|$language".toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    WorkManager.getInstance(context).enqueueUniqueWork("dub-$key", androidx.work.ExistingWorkPolicy.KEEP, request)
}

private fun enqueueDirectDownload(context: Context, url: String, name: String) {
    val uri = Uri.parse(url.trim())
    require(uri.scheme == "https" && uri.host != null) { "Enter a direct HTTPS media URL." }
    require(!uri.host.orEmpty().lowercase().contains("youtube.com") && !uri.host.orEmpty().lowercase().contains("youtu.be")) { "YouTube downloads are not supported. Import a video you own or are authorized to use." }
    File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "YouDub AI").mkdirs()
    val request = DownloadManager.Request(uri).setTitle(name.ifBlank { "Video download" }).setDescription("Saving authorized direct media link").setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED).setDestinationInExternalFilesDir(context, Environment.DIRECTORY_MOVIES, "YouDub AI/${name.ifBlank { "video" }.replace(Regex("[^A-Za-z0-9._-]"), "_")}.mp4")
    (context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
}

@Composable private fun HomeScreen(jobs: List<MediaJob>, selectedUri: Uri?, selectedTitle: String, onImport: () -> Unit, onTarget: (String) -> Unit, onStart: (Uri, String, String) -> Unit, onPlay: (Uri) -> Unit, onNavigate: (Tab) -> Unit) {
    var youtube by remember { mutableStateOf("") }; var metadata by remember { mutableStateOf<VideoMeta?>(null) }; var loading by remember { mutableStateOf(false) }; var error by remember { mutableStateOf("") }
    var language by remember { mutableStateOf(currentTarget) }; var expanded by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val workInfos by WorkManager.getInstance(context).getWorkInfosByTagLiveData("dubbing").observeAsState(emptyList())
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(22.dp)); Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(14.dp)).background(Lime), contentAlignment = Alignment.Center) { Icon(Icons.Default.GraphicEq, null, tint = Ink) }
            Spacer(Modifier.width(12.dp)); Column { Text("YouDub AI", fontSize = 22.sp, fontWeight = FontWeight.Bold); Text("Your voice. Any language.", color = Muted, fontSize = 12.sp) }
            Spacer(Modifier.weight(1f)); IconButton(onClick = { onNavigate(Tab.Settings) }) { Icon(Icons.Default.Tune, "Settings", tint = Muted) }
        }
        workInfos.filter { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }.forEach { info ->
            val progress = info.progress.getInt("progress", 0)
            val stage = info.progress.getString("stage") ?: "Waiting to start"
            Surface(color = Panel, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(top = 14.dp)) {
                Column(Modifier.padding(15.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Lime); Spacer(Modifier.width(10.dp)); Column(Modifier.weight(1f)) { Text("Dubbing in progress", fontWeight = FontWeight.SemiBold); Text(stage, color = Muted, fontSize = 12.sp) }; TextButton(onClick = { WorkManager.getInstance(context).cancelWorkById(info.id) }) { Text("Cancel", color = Color(0xFFFF8585)) } }
                    Spacer(Modifier.height(9.dp)); LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth(), color = Lime, trackColor = Panel2)
                    Text("$progress% · NVIDIA API usage may be subject to model access and quota limits.", Modifier.padding(top = 5.dp), fontSize = 10.sp, color = Muted)
                }
            }
        }
        Spacer(Modifier.height(26.dp)); Text("START A DUB", color = Lime, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
        Spacer(Modifier.height(10.dp)); Text("Make every video\nspeak your language.", fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(20.dp)); Surface(shape = RoundedCornerShape(18.dp), color = Panel, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("YouTube link", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(10.dp)); OutlinedTextField(value = youtube, onValueChange = { youtube = it; metadata = null; error = "" }, modifier = Modifier.fillMaxWidth(), placeholder = { Text("Paste a video URL", color = Muted) }, singleLine = true, leadingIcon = { Icon(Icons.Default.Link, null, tint = Muted) }, shape = RoundedCornerShape(13.dp), colors = fieldColors())
                Spacer(Modifier.height(9.dp)); Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = {
                        error = ""; if (!isYoutubeUrl(youtube)) { error = "Enter a valid YouTube watch or share URL." } else {
                            loading = true
                            (context as? ComponentActivity)?.lifecycleScope?.launch {
                                try { metadata = withContext(Dispatchers.IO) { fetchYoutubeMetadata(youtube) }; error = "YouTube allows metadata preview here, but this app does not download or bypass YouTube restrictions. Import an authorized local copy to dub." }
                                catch (e: Exception) { error = "Could not load video metadata: ${e.message ?: "unavailable"}" }
                                finally { loading = false }
                            }
                        }
                    }, colors = ButtonDefaults.buttonColors(containerColor = Panel2, contentColor = White), shape = RoundedCornerShape(12.dp)) { if (loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Icon(Icons.Default.Search, null, Modifier.size(17.dp)); Spacer(Modifier.width(6.dp)); Text("Preview link") }
                    Spacer(Modifier.weight(1f)); TextButton(onClick = onImport) { Icon(Icons.Default.VideoLibrary, null, Modifier.size(17.dp)); Spacer(Modifier.width(5.dp)); Text("Import video", color = Lime) }
                }
                if (error.isNotBlank()) { Spacer(Modifier.height(6.dp)); Text(error, color = if (metadata == null && !error.startsWith("YouTube allows")) Color(0xFFFF8585) else Muted, fontSize = 12.sp) }
                metadata?.let { m -> Spacer(Modifier.height(8.dp)); Row(verticalAlignment = Alignment.CenterVertically) { if (!m.thumbnail.isNullOrBlank()) AsyncImage(model = m.thumbnail, contentDescription = "Video thumbnail", modifier = Modifier.size(width = 94.dp, height = 56.dp).clip(RoundedCornerShape(8.dp))); Spacer(Modifier.width(10.dp)); Column { Text(m.title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp); Text("Duration ${m.duration}", color = Muted, fontSize = 12.sp) } } }
            }
        }
        Text("YouTube links are for metadata preview only. Tunneling is a playback hardware optimization; it cannot download videos. Import a local copy that you own or are authorized to use. This app will not bypass YouTube access or DRM restrictions.", Modifier.padding(top = 8.dp), color = Muted, fontSize = 11.sp, lineHeight = 15.sp)
        Spacer(Modifier.height(13.dp)); Surface(shape = RoundedCornerShape(18.dp), color = Panel, modifier = Modifier.fillMaxWidth().clickable { onImport() }) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(46.dp).clip(RoundedCornerShape(14.dp)).background(Panel2), contentAlignment = Alignment.Center) { Icon(Icons.Default.UploadFile, null, tint = Lime) }
                Spacer(Modifier.width(12.dp)); Column(Modifier.weight(1f)) { Text(if (selectedUri != null) selectedTitle else "Choose a video from device", fontWeight = FontWeight.SemiBold); Text(if (selectedUri != null) "Ready to process locally" else "MP4, MOV and other supported formats", color = Muted, fontSize = 12.sp) }
                Icon(Icons.Default.ChevronRight, null, tint = Muted)
            }
        }
        Spacer(Modifier.height(16.dp)); Text("DUB SETTINGS", color = Lime, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
        Spacer(Modifier.height(8.dp)); Surface(shape = RoundedCornerShape(18.dp), color = Panel, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("Translate into", color = Muted, fontSize = 12.sp); Spacer(Modifier.height(6.dp))
                Box { OutlinedButton(onClick = { expanded = true }, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.outlinedButtonColors(contentColor = White)) { Text(language, Modifier.weight(1f)); Icon(Icons.Default.ExpandMore, null) }; DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.background(Panel2)) { languages.forEach { DropdownMenuItem(text = { Text(it) }, onClick = { language = it; currentTarget = it; onTarget(it); expanded = false }) } } }
                Spacer(Modifier.height(10.dp)); Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.CloudQueue, null, tint = Lime, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("NVIDIA cloud dubbing", fontWeight = FontWeight.Medium); Spacer(Modifier.weight(1f)); Text("API key required", color = Muted, fontSize = 11.sp) }
            }
        }
        Spacer(Modifier.height(14.dp)); Button(onClick = { if (selectedUri != null) onStart(selectedUri, selectedTitle, language) else onImport() }, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp), colors = ButtonDefaults.buttonColors(containerColor = Lime, contentColor = Ink)) { Icon(Icons.Default.AutoAwesome, null); Spacer(Modifier.width(9.dp)); Text(if (selectedUri == null) "Select a video to start" else "Start dubbing", fontWeight = FontWeight.Bold) }
        if (selectedUri == null) Text("Local files only. YouTube URLs are used for metadata preview; no platform restrictions are bypassed.", Modifier.padding(top = 8.dp), color = Muted, fontSize = 11.sp)
        Spacer(Modifier.height(25.dp)); Row(verticalAlignment = Alignment.CenterVertically) { Text("Recent videos", fontSize = 18.sp, fontWeight = FontWeight.Bold); Spacer(Modifier.weight(1f)); TextButton(onClick = { onNavigate(Tab.History) }) { Text("See all", color = Lime) } }
        if (jobs.isEmpty()) EmptyCard("Your recent projects will appear here", Icons.Default.Movie)
        jobs.take(3).forEach { job -> JobCard(job, onOpen = { onNavigate(Tab.History) }, onPlay = { runCatching { onPlay(Uri.parse(job.sourceUri)) } }) }
        Spacer(Modifier.height(16.dp))
    }
}

private data class VideoMeta(val title: String, val duration: String, val thumbnail: String?)
private fun isYoutubeUrl(value: String): Boolean = runCatching {
    val uri = Uri.parse(value.trim())
    uri.scheme == "https" && (uri.host?.lowercase() ?: "") in setOf("youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be", "www.youtu.be") && (uri.host?.contains("youtu.be") == true && uri.lastPathSegment != null || uri.path?.startsWith("/watch") == true || uri.path?.startsWith("/shorts/") == true || uri.path?.startsWith("/embed/") == true)
}.getOrDefault(false)
private fun fetchYoutubeMetadata(url: String): VideoMeta {
    val canonical = "https://www.youtube.com/oembed?url=${java.net.URLEncoder.encode(url, "UTF-8")}&format=json"
    val connection = URL(canonical).openConnection() as HttpURLConnection
    connection.connectTimeout = 12_000; connection.readTimeout = 12_000; connection.requestMethod = "GET"
    try {
        if (connection.responseCode !in 200..299) throw IllegalStateException("metadata service returned HTTP ${connection.responseCode}")
        val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        return VideoMeta(json.optString("title", "YouTube video"), "Not exposed by oEmbed", json.optString("thumbnail_url").takeIf(String::isNotBlank))
    } finally { connection.disconnect() }
}

private val languages = listOf("English", "Spanish", "French", "German", "Mandarin Chinese", "Vietnamese", "Italian", "Hindi", "Japanese", "Korean", "Arabic", "Portuguese")

@Composable private fun DownloadsScreen(jobs: List<MediaJob>, onImport: () -> Unit, onPlay: (Uri) -> Unit, onDownload: (String, String) -> Unit) {
    var url by remember { mutableStateOf("") }; var name by remember { mutableStateOf("video") }; var msg by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        ScreenTitle("Downloads", "Your media and generated dub assets")
        Surface(shape = RoundedCornerShape(18.dp), color = Panel, modifier = Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) {
            Text("Save an authorized direct video link", fontWeight = FontWeight.SemiBold); Spacer(Modifier.height(5.dp)); Text("YouTube URLs are not downloadable here. Use a direct HTTPS media URL you have permission to save, or import a local file.", color = Muted, fontSize = 12.sp)
            Spacer(Modifier.height(10.dp)); OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("https://example.com/video.mp4") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), shape = RoundedCornerShape(12.dp), colors = fieldColors())
            Spacer(Modifier.height(8.dp)); Row { OutlinedTextField(name, { name = it }, Modifier.weight(1f), singleLine = true, label = { Text("File name") }, shape = RoundedCornerShape(12.dp), colors = fieldColors()); Spacer(Modifier.width(8.dp)); Button(onClick = { try { onDownload(url, name); msg = "Download queued in Android Download Manager." } catch (e: Exception) { msg = e.message ?: "Could not queue download." } }, colors = ButtonDefaults.buttonColors(containerColor = Lime, contentColor = Ink)) { Text("Download") } }
            if (msg.isNotBlank()) Text(msg, Modifier.padding(top = 7.dp), color = Muted, fontSize = 12.sp)
            TextButton(onClick = onImport) { Icon(Icons.Default.Add, null); Text("Import local video", color = Lime) }
        } }
        Spacer(Modifier.height(22.dp)); Text("DUB OUTPUTS", color = Lime, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
        if (jobs.none { it.outputAudio != null }) EmptyCard("Finished dubbed audio and subtitle files show up here", Icons.Default.DownloadDone)
        jobs.filter { it.outputAudio != null }.forEach { job ->
            Surface(color = Panel, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) { Column(Modifier.padding(15.dp)) {
                Text(job.title, fontWeight = FontWeight.SemiBold); Text("${job.targetLanguage} · audio + SRT captions", color = Muted, fontSize = 12.sp); Spacer(Modifier.height(8.dp))
                Text("Audio: ${FileLabel(job.outputAudio)}", color = White, fontSize = 12.sp); Text("Subtitles: ${FileLabel(job.subtitles)}", color = White, fontSize = 12.sp)
                Text("Files are stored in the app's Movies/YouDub AI folder. This version exports audio and SRT separately; it does not mux a replacement video track.", Modifier.padding(top = 7.dp), color = Muted, fontSize = 11.sp)
            } }
        }
        Spacer(Modifier.height(20.dp)); Text("DOWNLOAD HISTORY", color = Lime, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
        jobs.forEach { JobCard(it, onOpen = {}, onPlay = { onPlay(Uri.parse(it.sourceUri)) }) }
    }
}

private fun FileLabel(path: String?) = path?.substringAfterLast('/') ?: "not available"

@Composable private fun OfflineModelsScreen() {
    val offlineLanguages = remember { OfflineTranslator().supportedLanguages() }
    var target by remember { mutableStateOf("Spanish") }; var sample by remember { mutableStateOf("Hello, how are you?") }; var result by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }; var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        ScreenTitle("Offline models", "On-device tools available without NVIDIA access")
        Surface(color = Panel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.Translate, null, tint = Lime); Spacer(Modifier.width(10.dp)); Column { Text("Offline translation", fontWeight = FontWeight.SemiBold); Text("Google ML Kit language packs · on-device", color = Muted, fontSize = 11.sp) } }
            Spacer(Modifier.height(8.dp)); Text("The selected language pack is downloaded on first use. Once installed, translation itself works offline. This offline module does not provide video transcription or dubbing TTS; the complete dubbing pipeline requires cloud access.", color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
            Spacer(Modifier.height(12.dp)); OutlinedTextField(sample, { sample = it }, Modifier.fillMaxWidth(), label = { Text("Text to translate") }, shape = RoundedCornerShape(12.dp), colors = fieldColors())
            Spacer(Modifier.height(7.dp)); Row(verticalAlignment = Alignment.CenterVertically) { Text("Target", color = Muted); Spacer(Modifier.width(12.dp)); var expanded by remember { mutableStateOf(false) }; Box { TextButton(onClick = { expanded = true }) { Text(target, color = Lime) }; DropdownMenu(expanded, { expanded = false }) { offlineLanguages.forEach { DropdownMenuItem(text = { Text(it) }, onClick = { target = it; expanded = false }) } } }; Spacer(Modifier.weight(1f)); Button(enabled = !busy, onClick = { busy = true; error = ""; scope.launch { try { result = OfflineTranslator().translate(sample, "English", target) } catch (e: Exception) { error = e.message ?: "Translation model unavailable" } finally { busy = false } } }, colors = ButtonDefaults.buttonColors(containerColor = Lime, contentColor = Ink)) { if (busy) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp) else Text("Download & translate") } }
            if (error.isNotBlank()) Text(error, color = Color(0xFFFF8585), fontSize = 12.sp); if (result.isNotBlank()) { Spacer(Modifier.height(8.dp)); Text("On-device result", color = Lime, fontSize = 12.sp); Text(result) }
        } }
        Spacer(Modifier.height(14.dp)); InfoCard(Icons.Default.RecordVoiceOver, "Offline speech recognition", "Not bundled. Android system speech packs vary by device and are not managed by this app.")
        Spacer(Modifier.height(9.dp)); InfoCard(Icons.Default.RecordVoiceOver, "Offline voice generation", "Not bundled. Your installed Android TTS engine may have offline voices; cloud TTS is used for dubbing jobs.")
        Spacer(Modifier.height(9.dp)); InfoCard(Icons.Default.Storage, "Model storage", "ML Kit owns and manages downloaded translation packs. Remove packs in Android system settings if you need to free space.")
    }
}

@Composable private fun HistoryScreen(jobs: List<MediaJob>, onPlay: (Uri) -> Unit) {
    Column(Modifier.fillMaxSize().padding(20.dp)) { ScreenTitle("History", "Processing records saved on this device"); if (jobs.isEmpty()) EmptyCard("No projects yet. Import a video to get started.", Icons.Default.History)
        LazyColumn { items(jobs, key = { it.id }) { job -> JobCard(job, onOpen = {}, onPlay = { onPlay(Uri.parse(job.sourceUri)) }) } }
    }
}

@Composable private fun SettingsScreen() {
    val context = LocalContext.current; val secure = remember { SecureSettings(context) }; val scope = rememberCoroutineScope(); var apiKey by remember { mutableStateOf(secure.getApiKey()) }; var saved by remember { mutableStateOf(false) }; var modelReport by remember { mutableStateOf("") }; var checkingModels by remember { mutableStateOf(false) }
    var autoTranscription by rememberToggle(context, "automatic_transcription", true); var translation by rememberToggle(context, "translation", true); var dubbing by rememberToggle(context, "ai_dubbing", true); var originalAudio by rememberToggle(context, "original_audio", true); var originalCaptions by rememberToggle(context, "original_captions", false); var translatedCaptions by rememberToggle(context, "translated_captions", true); var autoDownload by rememberToggle(context, "automatic_download", false); var autoPlayback by rememberToggle(context, "automatic_playback", false); var background by rememberToggle(context, "background_processing", true)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        ScreenTitle("Settings", "Privacy, credentials and processing controls")
        Surface(color = Panel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.Key, null, tint = Lime); Spacer(Modifier.width(10.dp)); Text("NVIDIA API key", fontWeight = FontWeight.SemiBold) }
            Spacer(Modifier.height(5.dp)); Text("Stored using Android Keystore-backed encryption. Requests require a valid NVIDIA API Catalog key and available model/quota access. No key is bundled.", color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
            Spacer(Modifier.height(10.dp)); OutlinedTextField(apiKey, { apiKey = it; saved = false }, Modifier.fillMaxWidth(), singleLine = true, visualTransformation = PasswordVisualTransformation(), placeholder = { Text("nvapi-…") }, shape = RoundedCornerShape(12.dp), colors = fieldColors())
            Spacer(Modifier.height(8.dp)); Row(verticalAlignment = Alignment.CenterVertically) { Button(onClick = { secure.setApiKey(apiKey); saved = true }, colors = ButtonDefaults.buttonColors(containerColor = Lime, contentColor = Ink)) { Text(if (saved) "Saved securely" else "Save API key") }; Spacer(Modifier.width(8.dp)); TextButton(enabled = !checkingModels, onClick = { secure.setApiKey(apiKey); checkingModels = true; modelReport = ""; scope.launch { try { val found = withContext(Dispatchers.IO) { NvidiaClient(context).discoverModels() }; modelReport = if (found.isEmpty()) "No model IDs were listed; catalog access can vary by account." else "Catalog lists ${found.size} models. Required ASR/translation/TTS availability is not guaranteed by listing." } catch (e: Exception) { modelReport = e.message ?: "Model discovery failed." } finally { checkingModels = false } } }) { Text(if (checkingModels) "Checking…" else "Discover models", color = Lime) } }
            if (modelReport.isNotBlank()) Text(modelReport, Modifier.padding(top = 6.dp), color = Muted, fontSize = 11.sp)
        } }
        Spacer(Modifier.height(20.dp)); Text("PIPELINE CONTROLS", color = Lime, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
        listOf("Automatic transcription" to autoTranscription, "Translation" to translation, "AI dubbing" to dubbing, "Keep original background audio" to originalAudio, "Original captions" to originalCaptions, "Translated captions" to translatedCaptions, "Automatic download" to autoDownload, "Automatic playback" to autoPlayback, "Background processing" to background).forEachIndexed { i, entry ->
            val set = { checked: Boolean -> when (i) { 0 -> autoTranscription = checked; 1 -> translation = checked; 2 -> dubbing = checked; 3 -> originalAudio = checked; 4 -> originalCaptions = checked; 5 -> translatedCaptions = checked; 6 -> autoDownload = checked; 7 -> autoPlayback = checked; else -> background = checked } }
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) { Text(entry.first, Modifier.weight(1f), fontSize = 14.sp); Switch(checked = entry.second, onCheckedChange = set, colors = SwitchDefaults.colors(checkedThumbColor = Ink, checkedTrackColor = Lime)) }
        }
        Text("Individual controls are saved for user preference. The current cloud worker performs transcription, translation, and TTS when started; export/audio-mix controls are not yet applied.", color = Muted, fontSize = 11.sp, lineHeight = 16.sp)
    }
}

@Composable private fun PlayerScreen(uri: Uri, onBack: () -> Unit) {
    val context = LocalContext.current
    val player = remember(uri) {
        val selector = DefaultTrackSelector(context).apply { parameters = buildUponParameters().setTunnelingEnabled(true).build() }
        ExoPlayer.Builder(context).setTrackSelector(selector).build().apply { setMediaItem(MediaItem.fromUri(uri)); prepare(); playWhenReady = false }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    Column(Modifier.fillMaxSize().background(Ink)) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, null) }; Text("Player", fontWeight = FontWeight.SemiBold) }
        AndroidView(factory = { ctx -> PlayerView(ctx).apply { this.player = player; useController = true; setShowSubtitleButton(true) } }, modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f))
        Text(uri.lastPathSegment ?: "Local video", Modifier.padding(16.dp), fontWeight = FontWeight.Medium)
        Text("Media3 player uses Android's hardware decoder path when available. This player does not yet attach the separately generated MP3/SRT as selectable tracks.", Modifier.padding(horizontal = 16.dp), color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
    }
}

@Composable private fun JobCard(job: MediaJob, onOpen: () -> Unit, onPlay: () -> Unit) {
    Surface(color = Panel, shape = RoundedCornerShape(15.dp), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(Panel2), contentAlignment = Alignment.Center) { Icon(Icons.Default.Movie, null, tint = Lime) }
            Spacer(Modifier.width(11.dp)); Column(Modifier.weight(1f)) { Text(job.title, maxLines = 1, fontWeight = FontWeight.SemiBold, fontSize = 14.sp); Text("${job.targetLanguage} · ${job.status}", maxLines = 2, color = Muted, fontSize = 11.sp) }
            if (job.outputAudio == null && job.status.startsWith("Audio +")) Icon(Icons.Default.CheckCircle, null, tint = Lime)
            IconButton(onClick = onPlay) { Icon(Icons.Default.PlayCircle, "Play source video", tint = Lime) }
        }
    }
}

@Composable private fun ScreenTitle(title: String, subtitle: String) { Spacer(Modifier.height(12.dp)); Text(title, fontSize = 28.sp, fontWeight = FontWeight.Bold); Text(subtitle, color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 3.dp, bottom = 20.dp)) }
@Composable private fun EmptyCard(message: String, icon: androidx.compose.ui.graphics.vector.ImageVector) { Surface(color = Panel, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(top = 9.dp)) { Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) { Icon(icon, null, tint = Muted); Spacer(Modifier.width(10.dp)); Text(message, color = Muted, fontSize = 13.sp) } } }
@Composable private fun InfoCard(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String) { Surface(color = Panel, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) { Row(Modifier.padding(15.dp), verticalAlignment = Alignment.Top) { Icon(icon, null, tint = Lime, modifier = Modifier.padding(top = 2.dp)); Spacer(Modifier.width(11.dp)); Column { Text(title, fontWeight = FontWeight.SemiBold); Text(body, color = Muted, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 4.dp)) } } } }

@Composable private fun rememberToggle(context: Context, key: String, default: Boolean): androidx.compose.runtime.MutableState<Boolean> {
    val prefs = remember(context) { context.getSharedPreferences("user_preferences", Context.MODE_PRIVATE) }
    val state = remember(key) { mutableStateOf(prefs.getBoolean(key, default)) }
    LaunchedEffect(key, state.value) { prefs.edit().putBoolean(key, state.value).apply() }
    return state
}

@Composable private fun fieldColors() = OutlinedTextFieldDefaults.colors(focusedBorderColor = Lime, unfocusedBorderColor = Panel2, focusedTextColor = White, unfocusedTextColor = White, cursorColor = Lime, focusedLabelColor = Lime, unfocusedLabelColor = Muted)
