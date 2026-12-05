package dev.narfman0.dozer

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        // Debug builds can be set up over adb; release builds ignore these so other apps cannot reconfigure it.
        if (BuildConfig.DEBUG) {
            intent.getStringExtra("url")?.let { prefs.url = it }
            intent.getStringExtra("key")?.let { prefs.key = it }
            if (intent.hasExtra("callMode")) prefs.callMode = intent.getBooleanExtra("callMode", false)
            if (intent.hasExtra("bargeIn")) prefs.bargeIn = intent.getBooleanExtra("bargeIn", true)
            if (intent.hasExtra("voiceCallMic")) prefs.voiceCallMic = intent.getBooleanExtra("voiceCallMic", true)
        }
        val autostart = BuildConfig.DEBUG && intent.getBooleanExtra("start", false)
        forwardInjection(intent)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Screen(prefs, autostart) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        forwardInjection(intent)
    }

    /** Debug builds: `am start ... --es inject <wav path>` plays a file into the running service as if spoken. */
    private fun forwardInjection(intent: Intent) {
        val path = intent.getStringExtra("inject") ?: return
        if (BuildConfig.DEBUG && DozerState.mode.value == DozerState.Mode.LISTENING) {
            startService(Intent(this, ListenService::class.java).setAction(ListenService.ACTION_INJECT).putExtra("path", path))
        }
    }

    fun ignoringBatteryOptimizations(): Boolean =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    @SuppressLint("BatteryLife") // a personal always-on listener is the case this exemption exists for
    fun askToIgnoreBatteryOptimizations() = startActivity(
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
}

@Composable
private fun Screen(prefs: Prefs, autostart: Boolean) {
    val activity = androidx.activity.compose.LocalActivity.current as MainActivity
    val scope = rememberCoroutineScope()
    val mode by DozerState.mode.collectAsState()
    val lines by DozerState.lines.collectAsState()
    var url by remember { mutableStateOf(prefs.url) }
    var key by remember { mutableStateOf(prefs.key) }
    var bargeIn by remember { mutableStateOf(prefs.bargeIn) }
    var voiceCallMic by remember { mutableStateOf(prefs.voiceCallMic) }
    var callMode by remember { mutableStateOf(prefs.callMode) }
    var check by remember { mutableStateOf("") }
    var exempt by remember { mutableStateOf(activity.ignoringBatteryOptimizations()) }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) ListenService.start(activity)
        else DozerState.log("! microphone permission denied")
    }
    fun start() {
        prefs.url = url
        prefs.key = key
        if (!prefs.configured) {
            check = "Enter the server address and key first"
            return
        }
        val needed = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            ListenService.start(activity)
            if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                permissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        } else {
            permissions.launch(needed)
        }
    }
    LaunchedEffect(Unit) { if (autostart && mode == DozerState.Mode.STOPPED) start() }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Dozer", style = MaterialTheme.typography.headlineMedium)
        val stopped = mode == DozerState.Mode.STOPPED
        if (stopped) {
            OutlinedTextField(url, { url = it }, label = { Text("Server (host:8650)") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(key, { key = it }, label = { Text("Key") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Toggle("Stop when I talk over it", bargeIn) { bargeIn = it; prefs.bargeIn = it }
            Toggle("Voice-call microphone (echo cancelling)", voiceCallMic) { voiceCallMic = it; prefs.voiceCallMic = it }
            Toggle("Call audio while speaking (stops it hearing itself)", callMode) { callMode = it; prefs.callMode = it }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (stopped) {
                Button(onClick = { start() }) { Text("Start listening") }
                OutlinedButton(onClick = {
                    prefs.url = url
                    prefs.key = key
                    check = "Checking..."
                    scope.launch {
                        check = withContext(Dispatchers.IO) {
                            runCatching { DozerClient(prefs::serverConfig).status() }
                                .getOrElse { "Failed: ${it.message ?: it.javaClass.simpleName}" }
                        }
                    }
                }) { Text("Test connection") }
            } else {
                Button(onClick = { ListenService.send(activity, ListenService.ACTION_PAUSE) }) {
                    Text(if (mode == DozerState.Mode.PAUSED) "Resume" else "Pause")
                }
                OutlinedButton(onClick = { ListenService.send(activity, ListenService.ACTION_STOP) }) { Text("Stop") }
                Text(if (mode == DozerState.Mode.PAUSED) "Paused" else "Listening")
            }
        }
        if (check.isNotEmpty()) Text(check)
        if (!exempt) {
            OutlinedButton(onClick = {
                activity.askToIgnoreBatteryOptimizations()
                exempt = true
            }) { Text("Allow running in the background") }
        }
        val listState = rememberLazyListState()
        LaunchedEffect(lines.size) { if (lines.isNotEmpty()) listState.scrollToItem(lines.size - 1) }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState) {
            items(lines) { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, onChange)
    }
}
