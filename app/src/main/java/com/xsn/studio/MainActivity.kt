package com.xsn.studio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.MediaStore
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.ui.PlayerView
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

val Red = Color(0xFFE53935)
val Panel = Color(0xFF1A1A1A)

data class Clip(val uri: Uri, val dur: Long, val start: Long, val end: Long)

class MainActivity : ComponentActivity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Red, background = Color.Black, surface = Panel, onPrimary = Color.White)) {
                Surface(Modifier.fillMaxSize(), color = Color.Black) { Studio() }
            }
        }
    }
}

fun fmt(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

fun durOf(c: Context, u: Uri): Long {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(c, u)
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
    } catch (e: Exception) { 0L } finally { r.release() }
}

fun itemOf(c: Clip): MediaItem = MediaItem.Builder().setUri(c.uri)
    .setClippingConfiguration(
        MediaItem.ClippingConfiguration.Builder().setStartPositionMs(c.start).setEndPositionMs(c.end).build()
    ).build()

fun saveToGallery(c: Context, f: File): Boolean = try {
    val v = ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, "XSN_${System.currentTimeMillis()}.mp4")
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/XSN STUDIO")
    }
    val u = c.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v)!!
    c.contentResolver.openOutputStream(u)!!.use { o -> f.inputStream().use { it.copyTo(o) } }
    true
} catch (e: Exception) { false }

@OptIn(UnstableApi::class, ExperimentalMaterial3Api::class)
@Composable
fun Studio() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val clips = remember { mutableStateListOf<Clip>() }
    var sel by remember { mutableIntStateOf(0) }
    var ver by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var prog by remember { mutableFloatStateOf(0f) }
    var msg by remember { mutableStateOf("Video ekleyerek başla") }
    val exo = remember { ExoPlayer.Builder(ctx).build() }
    DisposableEffect(Unit) { onDispose { exo.release() } }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        uris.forEach { u ->
            val d = durOf(ctx, u)
            if (d > 0) clips.add(Clip(u, d, 0, d))
        }
        if (uris.isNotEmpty()) { sel = clips.size - 1; ver++; msg = "${clips.size} klip" }
    }
    val cur = clips.getOrNull(sel)
    var rec by remember { mutableStateOf(false) }
    var aspect by remember { mutableStateOf<Float?>(null) }
    var prompt by remember { mutableStateOf("") }
    var key by remember { mutableStateOf(ctx.getSharedPreferences("xsn", 0).getString("key", "") ?: "") }
    var showKey by remember { mutableStateOf(false) }
    var aiBusy by remember { mutableStateOf(false) }
    val screen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == android.app.Activity.RESULT_OK && r.data != null) {
            ctx.startForegroundService(Intent(ctx, RecService::class.java).putExtra("code", r.resultCode).putExtra("data", r.data))
            rec = true
            msg = "Kayıt başladı. Oyuna geç. Durdurmak için bildirimdeki Durdur'a bas veya buraya dön."
        }
    }

    LaunchedEffect(sel, ver, clips.size) {
        val c = clips.getOrNull(sel)
        if (c == null) exo.clearMediaItems() else { exo.setMediaItem(itemOf(c)); exo.prepare() }
    }

    fun export() {
        if (clips.isEmpty() || busy) return
        busy = true; prog = 0f; msg = "Dışa aktarılıyor..."
        val out = File(ctx.cacheDir, "out.mp4").also { it.delete() }
        val seq = EditedMediaItemSequence(clips.map { EditedMediaItem.Builder(itemOf(it)).apply {
            aspect?.let { a -> setEffects(Effects(listOf(), listOf(Presentation.createForAspectRatio(a, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)))) }
        }.build() })
        val t = Transformer.Builder(ctx).addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                scope.launch(Dispatchers.IO) {
                    val ok = saveToGallery(ctx, out)
                    withContext(Dispatchers.Main) {
                        busy = false
                        msg = if (ok) "Kaydedildi: Movies/XSN STUDIO" else "Galeriye kaydetme hatası"
                    }
                }
            }
            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                busy = false; msg = "Hata: ${exportException.errorCodeName}"
            }
        }).build()
        t.start(Composition.Builder(listOf(seq)).build(), out.path)
        scope.launch {
            val h = ProgressHolder()
            while (busy) { t.getProgress(h); prog = h.progress / 100f; delay(300) }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("XSN STUDIO", color = Red, style = MaterialTheme.typography.headlineSmall)
        AndroidView(
            factory = { PlayerView(it).apply { player = exo } },
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)
        )
        if (cur != null) {
            Text("Kırp: ${fmt(cur.start)} – ${fmt(cur.end)}  (${fmt(cur.end - cur.start)})", color = Color.White)
            RangeSlider(
                value = cur.start.toFloat()..cur.end.toFloat(),
                valueRange = 0f..cur.dur.toFloat(),
                onValueChange = { r ->
                    if (r.endInclusive - r.start > 500f) clips[sel] = cur.copy(start = r.start.toLong(), end = r.endInclusive.toLong())
                },
                onValueChangeFinished = { ver++ }
            )
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(clips) { i, c ->
                FilterChip(selected = i == sel, onClick = { sel = i },
                    label = { Text("Klip ${i + 1} · ${fmt(c.end - c.start)}") })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }, enabled = !busy) { Text("Klip Ekle") }
            OutlinedButton(onClick = { if (cur != null) { clips.removeAt(sel); sel = (sel - 1).coerceAtLeast(0); ver++ } }, enabled = !busy && cur != null) { Text("Sil") }
            Button(onClick = { export() }, enabled = !busy && clips.isNotEmpty()) { Text("Dışa Aktar") }
        }
        Button(onClick = {
            if (!rec) screen.launch(ctx.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
            else {
                ctx.startService(Intent(ctx, RecService::class.java).setAction("STOP"))
                rec = false
                msg = "Kayıt durdu. Birkaç saniye sonra Movies/XSN STUDIO klasöründe olur, Klip Ekle ile seç."
            }
        }, enabled = !busy) { Text(if (rec) "Kaydı Durdur" else "Ekran Kaydı Başlat") }
        OutlinedTextField(value = prompt, onValueChange = { prompt = it }, modifier = Modifier.fillMaxWidth(), label = { Text("AI'a ne yapacağını yaz") })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (key.isBlank()) { showKey = true; msg = "Önce Gemini API anahtarını gir" }
                else if (clips.isEmpty() || prompt.isBlank()) msg = "Klip ekle ve ne istediğini yaz"
                else {
                    aiBusy = true; msg = "AI videoyu izliyor..."
                    scope.launch {
                        try {
                            val p = AiEdit.plan(ctx, key, prompt, clips.toList())
                            clips.clear(); clips.addAll(p.clips); sel = 0; ver++; aspect = p.aspect
                            msg = "AI edit hazır: ${p.summary} Kontrol et, sonra Dışa Aktar."
                        } catch (e: Exception) { msg = "AI hatası: ${e.message}" }
                        aiBusy = false
                    }
                }
            }, enabled = !busy && !aiBusy) { Text(if (aiBusy) "AI çalışıyor..." else "AI ile Edit Yap") }
            TextButton(onClick = { showKey = !showKey }) { Text("API Anahtarı") }
        }
        if (showKey) OutlinedTextField(value = key, onValueChange = { key = it.trim(); ctx.getSharedPreferences("xsn", 0).edit().putString("key", key).apply() },
            visualTransformation = PasswordVisualTransformation(), label = { Text("Gemini API anahtarı") }, modifier = Modifier.fillMaxWidth())
        if (busy) LinearProgressIndicator(progress = { prog }, modifier = Modifier.fillMaxWidth())
        Text(msg, color = Color.LightGray)
    }
}

class RecService : Service() {
    private var mr: MediaRecorder? = null
    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var file: File? = null
    private var stopped = true

    override fun onBind(i: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i?.action == "STOP") { stopRec(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("rec", "Kayıt", NotificationManager.IMPORTANCE_LOW))
        val stopPi = PendingIntent.getService(this, 0, Intent(this, RecService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE)
        val act = Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Durdur", stopPi).build()
        val n = Notification.Builder(this, "rec").setContentTitle("XSN STUDIO ekranı kaydediyor")
            .setSmallIcon(android.R.drawable.ic_media_play).addAction(act).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        try {
            val code = i!!.getIntExtra("code", 0)
            val data = i.getParcelableExtra<Intent>("data")!!
            proj = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
            proj!!.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopRec() } }, null)
            val dm = resources.displayMetrics
            val s = minOf(1f, 1080f / dm.widthPixels)
            val w = (dm.widthPixels * s).toInt() / 2 * 2
            val h = (dm.heightPixels * s).toInt() / 2 * 2
            file = File(cacheDir, "rec.mp4").also { it.delete() }
            mr = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()).apply {
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setVideoSize(w, h)
                setVideoFrameRate(30)
                setVideoEncodingBitRate(8_000_000)
                setOutputFile(file!!.path)
                prepare()
            }
            vd = proj!!.createVirtualDisplay("xsn", w, h, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, mr!!.surface, null, null)
            mr!!.start()
            stopped = false
        } catch (e: Exception) {
            stopped = false
            stopRec()
        }
        return START_NOT_STICKY
    }

    private fun stopRec() {
        if (stopped) { stopSelf(); return }
        stopped = true
        try { mr?.stop() } catch (e: Exception) {}
        try { mr?.release() } catch (e: Exception) {}
        try { vd?.release() } catch (e: Exception) {}
        try { proj?.stop() } catch (e: Exception) {}
        val f = file
        val ctx = applicationContext
        if (f != null && f.exists() && f.length() > 0) Thread { saveToGallery(ctx, f) }.start()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}

const val MODEL = "gemini-flash-latest"

const val SYS = "Sen profesyonel bir video editörsün. Kullanıcının isteğine göre klipleri kesip sıralarsın. " +
    "Her klibin süresi ve belirli saniyelerden alınmış kareler verilecek. Sadece gördüğün karelere ve süreye göre karar ver; " +
    "emin olmadığın şeyi summary içinde dürüstçe söyle. SADECE şu JSON'u döndür: " +
    "{\"segments\":[{\"clip\":0,\"start\":1.5,\"end\":6.0}],\"aspect\":\"9:16\",\"summary\":\"kısa Türkçe açıklama\"}. " +
    "clip sıfırdan başlayan klip numarasıdır, start ve end saniyedir ve klip süresini aşamaz. " +
    "aspect sadece 9:16, 16:9, 1:1 olabilir veya kullanıcı belirtmediyse null olmalıdır."

object AiEdit {
    class Plan(val clips: List<Clip>, val aspect: Float?, val summary: String)

    private fun frames(ctx: Context, u: Uri, dur: Long, n: Int): List<Pair<Int, String>> {
        val r = MediaMetadataRetriever()
        val out = ArrayList<Pair<Int, String>>()
        try {
            r.setDataSource(ctx, u)
            for (i in 0 until n) {
                val t = dur * i / n + dur / (2 * n)
                val b = r.getFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                val s = Bitmap.createScaledBitmap(b, 320, (320f * b.height / b.width).toInt().coerceAtLeast(1), true)
                val bo = ByteArrayOutputStream()
                s.compress(Bitmap.CompressFormat.JPEG, 60, bo)
                out.add((t / 1000).toInt() to Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP))
            }
        } catch (e: Exception) {
        } finally { r.release() }
        return out
    }

    private fun call(key: String, body: String): String {
        var last = ""
        repeat(3) {
            val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent?key=$key")
                .openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true
            c.connectTimeout = 30000; c.readTimeout = 90000
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
            if (code in 200..299) {
                val p = JSONObject(text).getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts")
                return (0 until p.length()).joinToString("") { p.getJSONObject(it).optString("text") }
            }
            last = when (code) {
                429 -> "Ücretsiz limit doldu, biraz bekle."
                400, 403 -> "API anahtarı veya model yanlış olabilir."
                else -> "Hata $code"
            }
            if (code != 503 && code != 500) throw Exception(last)
            Thread.sleep(3000)
        }
        throw Exception("Sunucu yoğun, tekrar dene. ($last)")
    }

    suspend fun plan(ctx: Context, key: String, prompt: String, clips: List<Clip>): Plan = withContext(Dispatchers.IO) {
        val srcs = clips.map { it.uri }.distinct()
        val durs = srcs.map { durOf(ctx, it) }
        val parts = JSONArray().put(JSONObject().put("text", "İstek: $prompt"))
        val per = (24 / srcs.size).coerceIn(4, 16)
        srcs.forEachIndexed { i, u ->
            val n = minOf(per, (durs[i] / 1500).toInt().coerceAtLeast(2))
            parts.put(JSONObject().put("text", "Klip $i, süre ${durs[i] / 1000.0} sn. Kareler:"))
            for ((sec, b64) in frames(ctx, u, durs[i], n)) {
                parts.put(JSONObject().put("text", "${sec}. saniye:"))
                parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", b64)))
            }
        }
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYS))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
        val j = JSONObject(call(key, body.toString()))
        val segs = j.getJSONArray("segments")
        val out = ArrayList<Clip>()
        for (k in 0 until segs.length()) {
            val s = segs.getJSONObject(k)
            val ci = s.getInt("clip")
            if (ci !in srcs.indices) continue
            val d = durs[ci]
            val a = (s.getDouble("start") * 1000).toLong().coerceIn(0, d)
            val b = (s.getDouble("end") * 1000).toLong().coerceIn(0, d)
            if (b - a >= 500) out.add(Clip(srcs[ci], d, a, b))
        }
        if (out.isEmpty()) throw Exception("AI geçerli bir kesim üretmedi, isteği değiştirip tekrar dene.")
        val ratio = when (j.optString("aspect", "")) { "9:16" -> 9f / 16f; "16:9" -> 16f / 9f; "1:1" -> 1f; else -> null }
        Plan(out, ratio, j.optString("summary", ""))
    }
}
