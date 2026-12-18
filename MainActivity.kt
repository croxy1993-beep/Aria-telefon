package com.aria.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

private val Blue = Color(0xFF3D8BFF)
private val Cyan = Color(0xFF5FD4FF)
private val Bg = Color(0xFF020611)
private val CardBg = Color(0xFF0A1330)
private val TextC = Color(0xFFEAF2FF)
private val Dim = Color(0xFF8FB0E8)

data class Msg(val user: Boolean, val text: String)

class Store(ctx: Context) {
    private val p = ctx.getSharedPreferences("aria", Context.MODE_PRIVATE)

    var base: String
        get() = p.getString("base", "") ?: ""
        set(v) { p.edit().putString("base", v).apply() }
    var token: String
        get() = p.getString("token", "") ?: ""
        set(v) { p.edit().putString("token", v).apply() }
    var geminiKey: String
        get() = p.getString("gkey", "") ?: ""
        set(v) { p.edit().putString("gkey", v).apply() }
    var speak: Boolean
        get() = p.getBoolean("speak", true)
        set(v) { p.edit().putBoolean("speak", v).apply() }
    var mode: String
        get() = p.getString("mode", "pc") ?: "pc"
        set(v) { p.edit().putString("mode", v).apply() }
}

object Api {
    private var model: String? = null

    fun call(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        readTimeout: Int = 20000
    ): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 8000
        c.readTimeout = readTimeout
        for ((k, v) in headers) c.setRequestProperty(k, v)
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        if (code !in 200..299) throw IOException("HTTP $code $text".take(200))
        return text
    }

    private fun pcHeaders(s: Store) = mapOf("X-Aria-Token" to s.token)

    fun statusPc(s: Store): String {
        if (s.base.isEmpty()) return ""
        val r = call("GET", s.base + "/api/status", pcHeaders(s), null, 6000)
        return "Bilgisayar bağlı. " + JSONObject(r).optString("status", "")
    }

    fun askPc(s: Store, text: String): String {
        if (s.base.isEmpty()) return "Önce bilgisayara bağlan: Ayarlar > QR kodu okut."
        val body = JSONObject().put("text", text).toString()
        val r = call("POST", s.base + "/api/ask", pcHeaders(s), body, 100000)
        return JSONObject(r).optString("reply", "").ifEmpty { "(cevap yok)" }
    }

    fun cmdPc(s: Store, cmd: String): String {
        if (s.base.isEmpty()) return "Önce bilgisayara bağlan."
        val body = JSONObject().put("cmd", cmd).toString()
        val r = call("POST", s.base + "/api/cmd", pcHeaders(s), body, 20000)
        return JSONObject(r).optString("result", "Tamam.")
    }

    private fun pickModel(key: String): String {
        model?.let { return it }
        val r = call(
            "GET", "https://generativelanguage.googleapis.com/v1beta/models?pageSize=200",
            mapOf("x-goog-api-key" to key), null, 15000
        )
        val arr = JSONObject(r).getJSONArray("models")
        val skip = listOf("tts", "image", "audio", "live", "embedding", "aqa", "imagen", "veo", "robotics", "computer-use", "native")
        val names = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val methods = o.optJSONArray("supportedGenerationMethods") ?: continue
            var ok = false
            for (j in 0 until methods.length()) if (methods.getString(j) == "generateContent") ok = true
            if (!ok) continue
            val n = o.getString("name").removePrefix("models/")
            if (!n.startsWith("gemini") || skip.any { n.contains(it) }) continue
            names.add(n)
        }
        names.sortDescending()
        val pick = names.firstOrNull { it.contains("flash") && !it.contains("lite") && !it.contains("exp") && !it.contains("preview") }
            ?: names.firstOrNull { it.contains("flash") }
            ?: names.firstOrNull()
            ?: throw IOException("Bu anahtarla kullanılabilir Gemini modeli yok.")
        model = pick
        return pick
    }

    fun askPhone(s: Store, history: List<Msg>, text: String): String {
        val key = s.geminiKey
        if (key.isEmpty()) return "Önce Ayarlar'dan Gemini API anahtarını gir."
        val m = pickModel(key)
        val contents = JSONArray()
        for (h in history.takeLast(20)) {
            contents.put(
                JSONObject().put("role", if (h.user) "user" else "model")
                    .put("parts", JSONArray().put(JSONObject().put("text", h.text)))
            )
        }
        contents.put(
            JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", text)))
        )
        val system = "Sen Aria'sın, Android telefondaki asistan. Türkçe, kısa ve net cevap ver. Cevabın sesli okunacak, madde işareti ve emoji kullanma."
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
        val r = call(
            "POST", "https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent",
            mapOf("x-goog-api-key" to key), body.toString(), 60000
        )
        val parts = JSONObject(r).getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts")
        val sb = StringBuilder()
        for (i in 0 until parts.length()) sb.append(parts.getJSONObject(i).optString("text", ""))
        return sb.toString().trim().ifEmpty { "Cevap alamadım." }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AriaApp() }
    }
}

@Composable
fun AriaApp() {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Blue, secondary = Cyan, background = Bg, surface = CardBg,
            onBackground = TextC, onSurface = TextC, onPrimary = Bg
        )
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = Bg) { AriaScreens() }
    }
}

@Composable
fun rememberTts(ctx: Context): TextToSpeech? {
    var tts by remember { mutableStateOf<TextToSpeech?>(null) }
    DisposableEffect(Unit) {
        var t: TextToSpeech? = null
        t = TextToSpeech(ctx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                t?.language = Locale("tr", "TR")
                tts = t
            }
        }
        onDispose {
            t?.stop()
            t?.shutdown()
        }
    }
    return tts
}

@Composable
fun Bubble(m: Msg) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = if (m.user) Arrangement.End else Arrangement.Start
    ) {
        Surface(shape = RoundedCornerShape(14.dp), color = if (m.user) Color(0xFF1E4FBF) else CardBg) {
            Text(m.text, Modifier.padding(12.dp).widthIn(max = 300.dp), color = TextC, fontSize = 15.sp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AriaScreens() {
    val ctx = LocalContext.current
    val store = remember { Store(ctx) }
    val scope = rememberCoroutineScope()
    val msgs = remember { mutableStateListOf<Msg>() }
    var screen by remember { mutableStateOf("chat") }
    var mode by remember { mutableStateOf(store.mode) }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var pcState by remember { mutableStateOf("") }
    var paired by remember { mutableStateOf(store.base.isNotEmpty()) }
    val tts = rememberTts(ctx)
    val listState = rememberLazyListState()

    fun speak(text: String) {
        if (store.speak) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "aria")
    }

    fun send(text: String) {
        if (text.isBlank() || busy) return
        val history = msgs.toList()
        val currentMode = mode
        msgs.add(Msg(true, text))
        input = ""
        busy = true
        scope.launch {
            val reply = try {
                withContext(Dispatchers.IO) {
                    if (currentMode == "pc") Api.askPc(store, text) else Api.askPhone(store, history, text)
                }
            } catch (e: Exception) {
                "Hata: " + (e.message ?: "bilinmeyen hata")
            }
            msgs.add(Msg(false, reply))
            busy = false
            speak(reply)
        }
    }

    fun runCmd(cmd: String) {
        if (busy) return
        busy = true
        scope.launch {
            val r = try {
                withContext(Dispatchers.IO) { Api.cmdPc(store, cmd) }
            } catch (e: Exception) {
                "Hata: " + (e.message ?: "bilinmeyen hata")
            }
            msgs.add(Msg(false, r))
            busy = false
        }
    }

    fun pair(raw: String) {
        val u = Uri.parse(raw)
        val host = u.host
        val port = u.port
        val t = u.getQueryParameter("t")
        if (host.isNullOrEmpty() || port < 0 || t.isNullOrEmpty()) {
            Toast.makeText(ctx, "Bu QR kod Aria'ya ait değil.", Toast.LENGTH_LONG).show()
            return
        }
        store.base = "http://$host:$port"
        store.token = t
        paired = true
        msgs.add(Msg(false, "Bilgisayara bağlandı: $host"))
    }

    fun scan() {
        try {
            GmsBarcodeScanning.getClient(ctx).startScan()
                .addOnSuccessListener { b -> b.rawValue?.let { pair(it) } }
                .addOnFailureListener { e ->
                    Toast.makeText(ctx, "QR okunamadı: " + (e.message ?: ""), Toast.LENGTH_LONG).show()
                }
        } catch (e: Exception) {
            Toast.makeText(ctx, "QR tarayıcı açılamadı: " + (e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    val speechLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val t = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!t.isNullOrBlank()) send(t)
    }

    fun listen() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Aria dinliyor…")
        }
        try {
            speechLauncher.launch(i)
        } catch (e: Exception) {
            Toast.makeText(ctx, "Bu telefonda sesle yazma bulunamadı.", Toast.LENGTH_LONG).show()
        }
    }

    LaunchedEffect(paired) {
        pcState = if (paired) {
            try { withContext(Dispatchers.IO) { Api.statusPc(store) } } catch (e: Exception) { "Bilgisayara ulaşılamadı. Aynı Wi-Fi'de misin?" }
        } else ""
    }
    LaunchedEffect(msgs.size) {
        if (msgs.isNotEmpty()) listState.animateScrollToItem(msgs.size - 1)
    }

    if (screen == "settings") {
        SettingsScreen(
            store = store,
            onBack = { screen = "chat"; paired = store.base.isNotEmpty() },
            onScan = { scan() },
            onUnpair = { store.base = ""; store.token = ""; paired = false }
        )
        return
    }

    val quick = listOf(
        "⏯" to "play_pause", "⏭" to "next", "🔉" to "volume_down", "🔊" to "volume_up",
        "🔇" to "mute", "⚡ Marx" to "plugin_start:Marx", "🎮 Oyun" to "game_on", "🔒" to "lock"
    )

    Column(Modifier.fillMaxSize().background(Bg).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("ARIA", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = TextC)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { screen = "settings" }) { Text("Ayarlar") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = mode == "pc", onClick = { mode = "pc"; store.mode = "pc" }, label = { Text("Bilgisayar") })
            FilterChip(selected = mode == "phone", onClick = { mode = "phone"; store.mode = "phone" }, label = { Text("Telefon") })
        }
        Text(
            if (mode == "pc") (if (paired) pcState else "Bilgisayara bağlı değil") else "Telefondaki Gemini ile konuşuyorsun",
            color = Dim, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp)
        )
        if (mode == "pc" && !paired) {
            Card(colors = CardDefaults.cardColors(containerColor = CardBg), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Bilgisayarını yönetmek için bağlan", color = TextC, fontWeight = FontWeight.SemiBold)
                    Text("Bilgisayarda Aria > Ayarlar > Telefon sekmesinde çıkan QR kodu okut.", color = Dim, fontSize = 13.sp)
                    Button(onClick = { scan() }) { Text("QR kodu okut") }
                }
            }
        }
        if (mode == "pc" && paired) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                quick.forEach { (label, cmd) ->
                    OutlinedButton(onClick = { runCmd(cmd) }) { Text(label) }
                }
            }
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp)) {
            items(msgs) { m -> Bubble(m) }
        }
        if (busy) Text("Aria düşünüyor…", color = Cyan, fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = input, onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Aria'ya yaz…") },
                maxLines = 4
            )
            Button(onClick = { listen() }) { Text("🎤") }
            Button(onClick = { send(input) }, enabled = !busy) { Text("Gönder") }
        }
    }
}

@Composable
fun SettingsScreen(store: Store, onBack: () -> Unit, onScan: () -> Unit, onUnpair: () -> Unit) {
    var key by remember { mutableStateOf(store.geminiKey) }
    var speak by remember { mutableStateOf(store.speak) }
    var base by remember { mutableStateOf(store.base) }

    Column(
        Modifier.fillMaxSize().background(Bg).padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Ayarlar", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = TextC)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                store.geminiKey = key.trim()
                store.speak = speak
                onBack()
            }) { Text("Kaydet ve dön") }
        }
        Text("Bilgisayar bağlantısı", color = Cyan, fontWeight = FontWeight.SemiBold)
        Text(if (base.isEmpty()) "Bağlı değil" else base, color = Dim, fontSize = 13.sp)
        Button(onClick = { onScan() }) { Text("QR kodu okut") }
        OutlinedButton(onClick = { onUnpair(); base = "" }) { Text("Bağlantıyı sil") }

        Text("Telefonda Gemini", color = Cyan, fontWeight = FontWeight.SemiBold)
        Text("Telefon modunda konuşmak için kendi Gemini API anahtarın gerekir (aistudio.google.com/apikey).", color = Dim, fontSize = 13.sp)
        OutlinedTextField(
            value = key, onValueChange = { key = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("API anahtarı") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Switch(checked = speak, onCheckedChange = { speak = it })
            Text("Cevapları sesli oku", color = TextC)
        }
    }
}
