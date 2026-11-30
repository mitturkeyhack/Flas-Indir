package com.mitturkeyhack.flasindir

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

fun nameFromUrl(u: String): String {
    val seg = try {
        Uri.parse(u).lastPathSegment ?: ""
    } catch (e: Exception) {
        ""
    }
    val clean = seg.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
    return if (clean.isBlank() || !clean.contains('.')) "windows.iso" else clean
}

fun fmtSize(b: Long): String {
    if (b < 0) return "?"
    val gb = b / 1073741824.0
    return if (gb >= 1) String.format(Locale("tr", "TR"), "%.2f GB", gb)
    else String.format(Locale("tr", "TR"), "%.1f MB", b / 1048576.0)
}

fun fmtSpeed(bps: Long): String = String.format(Locale("tr", "TR"), "%.1f MB/sn", bps / 1048576.0)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val testUrl = intent?.getStringExtra("test_url")
        if (testUrl != null) {
            getExternalFilesDir(null)
            DownloadService.start(this, testUrl, nameFromUrl(testUrl), null, intent?.getStringExtra("test_dir"))
        }
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) { Root() }
            }
        }
    }
}

@Composable
fun Root() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences("p", Context.MODE_PRIVATE) }
    var url by remember { mutableStateOf(prefs.getString("url", "") ?: "") }
    var folder by remember { mutableStateOf(prefs.getString("folder", null)) }
    var web by remember { mutableStateOf(false) }
    var ventoy by remember { mutableStateOf(false) }
    val st by Dl.state.collectAsState()

    val current = remember { Update.currentCode(ctx) }
    var latest by remember { mutableStateOf<Int?>(null) }
    var updMsg by remember { mutableStateOf("") }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        latest = withContext(Dispatchers.IO) { Update.latestCode() }
    }

    val doUpdate: () -> Unit = {
        scope.launch(Dispatchers.IO) {
            try {
                updMsg = "İndiriliyor %0"
                Update.downloadAndInstall(ctx) { updMsg = "İndiriliyor %$it" }
                updMsg = "Kurulum ekranı açıldı"
            } catch (e: Update.NeedPermission) {
                updMsg = "İzin ekranında izin ver, sonra Güncelle'ye tekrar bas"
            } catch (e: Exception) {
                updMsg = "Güncelleme indirilemedi: ${e.message}"
            }
        }
    }
    val doCheck: () -> Unit = {
        scope.launch {
            val l = withContext(Dispatchers.IO) { Update.latestCode() }
            latest = l
            val msg = when {
                l == null -> "Sürüm bilgisine ulaşılamadı"
                l > current -> "Yeni sürüm var"
                else -> "Uygulama güncel"
            }
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        }
    }

    if (web) {
        WebScreen(
            onLink = {
                url = it
                prefs.edit().putString("url", it).apply()
                web = false
            },
            onClose = { web = false }
        )
    } else if (ventoy) {
        VentoyScreen(onClose = {
            Vt.reset()
            ventoy = false
        })
    } else {
        when (st.phase) {
            Phase.IDLE, Phase.ERROR -> HomeScreen(
                url = url,
                onUrl = {
                    url = it
                    prefs.edit().putString("url", it).apply()
                },
                folder = folder,
                onFolder = {
                    folder = it
                    prefs.edit().putString("folder", it).apply()
                },
                st = st,
                onWeb = { web = true },
                version = current,
                newVersion = latest?.takeIf { it > current },
                updMsg = updMsg,
                onUpdate = doUpdate,
                onCheck = doCheck,
                onVentoy = { ventoy = true }
            )
            Phase.DOWNLOADING, Phase.RETRYING, Phase.PAUSED -> ProgressScreen(st, url, folder)
            Phase.DONE, Phase.HASHING -> DoneScreen(st, folder)
        }
    }
}

@Composable
fun HomeScreen(
    url: String,
    onUrl: (String) -> Unit,
    folder: String?,
    onFolder: (String) -> Unit,
    st: DlState,
    onWeb: () -> Unit,
    version: Int,
    newVersion: Int?,
    updMsg: String,
    onUpdate: () -> Unit,
    onCheck: () -> Unit,
    onVentoy: () -> Unit
) {
    val ctx = LocalContext.current
    var err by remember { mutableStateOf<String?>(null) }
    val folderName = remember(folder) {
        folder?.let {
            try {
                DocumentFile.fromTreeUri(ctx, Uri.parse(it))?.name
            } catch (e: Exception) {
                null
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            try {
                ctx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (e: Exception) {
            }
            onFolder(uri.toString())
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Flaş İndir", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onCheck) { Text("v$version") }
        }
        if (newVersion != null) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Yeni sürüm var: v$newVersion", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (updMsg.isEmpty()) "Uygulama içinden indirip kurar" else updMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Button(onClick = onUpdate) { Text("Güncelle") }
                }
            }
        }
        Text(
            "Büyük dosyaları flash diske direkt indirir. Bağlantı koparsa kaldığı yerden devam eder.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (st.phase == Phase.ERROR && st.message.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    st.message,
                    modifier = Modifier.padding(12.dp),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        OutlinedTextField(
            value = url,
            onValueChange = onUrl,
            label = { Text("İndirme linki") },
            placeholder = { Text("https://…/Win10_Turkish_x64.iso") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 4
        )
        OutlinedButton(onClick = onWeb, modifier = Modifier.fillMaxWidth()) {
            Text("Microsoft sayfasından link al")
        }
        OutlinedButton(onClick = onVentoy, modifier = Modifier.fillMaxWidth()) {
            Text("Flash diski Ventoy yap")
        }

        Text("Kaydedilecek yer", style = MaterialTheme.typography.labelLarge)
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (folder == null) "Klasör seçilmedi" else "Flash disk (OTG)",
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Text(
                        folderName ?: "Flash diski tak, Seç'e dokun ve flash diskin ana klasörünü seç",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = { picker.launch(null) }) { Text("Seç") }
            }
        }

        err?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }

        Button(
            onClick = {
                val u = url.trim()
                when {
                    !(u.startsWith("http://") || u.startsWith("https://")) -> err = "Geçerli bir link gir"
                    folder == null -> err = "Önce flash diskteki klasörü seç"
                    else -> {
                        err = null
                        DownloadService.start(ctx, u, nameFromUrl(u), folder, null)
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("İndirmeye başla") }

        Text(
            "Not: Windows ISO 4 GB'tan büyük. Flash diskte Ventoy kurulu olmalı (exFAT). FAT32 flash diske sığmaz.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
fun ProgressScreen(st: DlState, url: String, folder: String?) {
    val ctx = LocalContext.current
    val p = if (st.total > 0) (st.done.toFloat() / st.total).coerceIn(0f, 1f) else 0f
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(st.fileName, style = MaterialTheme.typography.titleMedium)
        Text(
            if (st.phase == Phase.PAUSED) "Duraklatıldı" else "Flash diske kaydediliyor",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("${fmtSize(st.done)} / ${fmtSize(st.total)}", style = MaterialTheme.typography.bodyMedium)
            Text(
                "%${(p * 100).toInt()} · ${fmtSpeed(st.speedBps)}",
                style = MaterialTheme.typography.bodyMedium
            )
        }
        if (st.phase == Phase.RETRYING && st.message.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(st.message, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            if (st.phase == Phase.PAUSED) {
                Button(
                    onClick = { DownloadService.start(ctx, url, st.fileName, folder, null) },
                    modifier = Modifier.weight(1f)
                ) { Text("Devam et") }
            } else {
                OutlinedButton(
                    onClick = { DownloadService.send(ctx, DownloadService.ACTION_PAUSE) },
                    modifier = Modifier.weight(1f)
                ) { Text("Duraklat") }
            }
            OutlinedButton(
                onClick = {
                    if (st.phase == Phase.PAUSED) {
                        Dl.state.value = DlState()
                    } else {
                        DownloadService.send(ctx, DownloadService.ACTION_CANCEL)
                    }
                },
                modifier = Modifier.weight(1f)
            ) { Text("İptal") }
        }
    }
}

@Composable
fun DoneScreen(st: DlState, folder: String?) {
    val ctx = LocalContext.current
    var expected by remember { mutableStateOf("") }
    var steps by remember { mutableStateOf(false) }
    val sizeOk = st.total <= 0 || st.done == st.total

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("İndirme tamamlandı", style = MaterialTheme.typography.headlineSmall)
        Text(st.fileName, style = MaterialTheme.typography.bodyMedium)
        Text(
            if (sizeOk) "Boyut doğru: ${fmtSize(st.done)}" else "Boyut eksik görünüyor, yeniden indir",
            color = if (sizeOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium
        )

        Text("Dosya doğrulama (isteğe bağlı)", style = MaterialTheme.typography.labelLarge)
        OutlinedTextField(
            value = expected,
            onValueChange = { expected = it },
            label = { Text("Beklenen SHA-256") },
            modifier = Modifier.fillMaxWidth(),
            maxLines = 3
        )
        if (st.phase == Phase.HASHING) {
            val hp = if (st.done > 0) (st.hashDone.toFloat() / st.done).coerceIn(0f, 1f) else 0f
            LinearProgressIndicator(progress = { hp }, modifier = Modifier.fillMaxWidth())
            Text("Doğrulanıyor… %${(hp * 100).toInt()}", style = MaterialTheme.typography.bodySmall)
        } else {
            OutlinedButton(
                onClick = { DownloadService.startHash(ctx, st.fileName, folder, expected) },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Doğrula") }
        }
        if (st.hash.isNotEmpty()) {
            Text("SHA-256: ${st.hash}", style = MaterialTheme.typography.bodySmall)
            val msg = when (st.verified) {
                true -> "Eşleşti, dosya bozuk değil"
                false -> "Eşleşmedi, dosyayı yeniden indir"
                null -> "Hesaplandı. Microsoft sayfasındaki değerle karşılaştır."
            }
            Text(
                msg,
                color = if (st.verified == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyMedium
            )
        }

        Spacer(Modifier.height(4.dp))
        Button(onClick = { steps = true }, modifier = Modifier.fillMaxWidth()) { Text("Adımları göster") }
        OutlinedButton(
            onClick = { Dl.state.value = DlState() },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Yeni indirme") }
    }

    if (steps) {
        AlertDialog(
            onDismissRequest = { steps = false },
            confirmButton = { TextButton(onClick = { steps = false }) { Text("Tamam") } },
            title = { Text("Windows kurulumu") },
            text = {
                Text(
                    "1. Flash diske Ventoy'u (ventoy.net) bir bilgisayarda kurmuş olmalısın.\n" +
                        "2. ISO dosyası flash diskte, hazır.\n" +
                        "3. Flash diski ablanın bilgisayarına tak ve bilgisayarı aç.\n" +
                        "4. Açılırken boot menüsü tuşuna bas (Asus için çoğunlukla ESC, olmazsa F8) ve flash diski seç.\n" +
                        "5. Ventoy listesinden Windows ISO'sunu seçip kurulumu başlat."
                )
            }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebScreen(onLink: (String) -> Unit, onClose: () -> Unit) {
    BackHandler { onClose() }
    var web by remember { mutableStateOf<WebView?>(null) }
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = { web?.loadUrl(WIN10) }) { Text("Windows 10") }
            OutlinedButton(onClick = { web?.loadUrl(WIN11) }) { Text("Windows 11") }
            TextButton(onClick = onClose) { Text("Kapat") }
        }
        AndroidView(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            factory = { c ->
                WebView(c).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val u = request.url.toString()
                            if (isIsoLink(u)) {
                                onLink(u)
                                return true
                            }
                            return false
                        }
                    }
                    setDownloadListener { u, _, _, _, _ -> onLink(u) }
                    loadUrl(WIN10)
                    web = this
                }
            }
        )
    }
}

private const val WIN10 = "https://www.microsoft.com/software-download/windows10ISO"
private const val WIN11 = "https://www.microsoft.com/software-download/windows11"

private fun isIsoLink(u: String): Boolean {
    val l = u.lowercase()
    return l.contains(".iso") && l.contains("microsoft")
}

@Composable
fun VentoyScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val vs by Vt.state.collectAsState()
    var confirm by remember { mutableStateOf("") }
    var warn by remember { mutableStateOf<String?>(null) }
    val working = vs.phase == VPhase.WORKING

    LaunchedEffect(Unit) { Vt.scan(ctx) }
    androidx.compose.runtime.DisposableEffect(working) {
        view.keepScreenOn = working
        onDispose { view.keepScreenOn = false }
    }
    BackHandler(enabled = true) { if (!working) onClose() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            if (working) "Ventoy kuruluyor" else if (vs.phase == VPhase.DONE) "Ventoy kuruldu" else "Flash diski Ventoy yap",
            style = MaterialTheme.typography.headlineSmall
        )

        when (vs.phase) {
            VPhase.IDLE, VPhase.SEARCHING -> {
                Text("Flash disk aranıyor…", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "USB izni sorulursa onayla.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            VPhase.ERROR -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        vs.message,
                        modifier = Modifier.padding(12.dp),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                Button(onClick = { Vt.scan(ctx) }, modifier = Modifier.fillMaxWidth()) { Text("Tekrar ara") }
            }
            VPhase.READY -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(vs.deviceName, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "${fmtSize(vs.sizeBytes)} · bulundu",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            "Flash diskteki her şey silinir",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.error
                        )
                        Text(
                            "Önemli dosyaların varsa önce başka yere kopyala. Kurulum sırasında flash diski çıkarma.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                OutlinedTextField(
                    value = confirm,
                    onValueChange = {
                        confirm = it
                        warn = null
                    },
                    label = { Text("Onaylamak için SİL yaz") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                warn?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                Button(
                    onClick = {
                        if (confirm.trim().uppercase(Locale("tr", "TR")) == "SİL") {
                            Vt.install(ctx)
                        } else {
                            warn = "Onaylamak için kutuya SİL yaz"
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Ventoy'u kur") }
            }
            VPhase.WORKING, VPhase.DONE -> {
                val labels = listOf(
                    "Ventoy dosyaları indiriliyor",
                    "Flash'ın gerçek kapasitesi ölçülüyor",
                    "Bölümler oluşturuluyor",
                    "Önyükleme dosyaları yazılıyor",
                    "Kontrol ediliyor"
                )
                val doneLabels = listOf(
                    "Ventoy dosyaları indirildi",
                    "Kapasite ölçüldü",
                    "Bölümler oluşturuldu",
                    "Önyükleme dosyaları yazıldı",
                    "Kontrol edildi"
                )
                for (i in labels.indices) {
                    val mark = when {
                        vs.phase == VPhase.DONE || vs.stage > i -> "✓"
                        vs.stage == i -> "…"
                        else -> "○"
                    }
                    val text = if (mark == "✓") doneLabels[i] else labels[i]
                    Text("$mark  $text", style = MaterialTheme.typography.bodyLarge)
                }
                val p = if (vs.phase == VPhase.DONE) 1f else ((vs.stage * 100 + vs.pct) / 500f).coerceIn(0f, 1f)
                LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                if (vs.phase == VPhase.DONE) {
                    if (vs.message.isNotEmpty()) {
                        Text(vs.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    }
                    Text(
                        "Flash disk Ventoy oldu. Şimdi çıkarıp tekrar tak, sonra ISO'yu indir.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("Kapat") }
                } else {
                    Text(
                        "Kurulum sırasında flash diski çıkarma ve uygulamayı kapatma.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (!working && vs.phase != VPhase.DONE) {
            OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("Geri") }
        }
    }
}
