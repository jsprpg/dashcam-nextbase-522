package com.dashsync.nb522.ui.settings

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dashsync.nb522.BuildConfig
import com.dashsync.nb522.camera.CameraDetection
import com.dashsync.nb522.camera.CameraDiagnostics
import com.dashsync.nb522.container
import com.dashsync.nb522.data.secure.SecureStore
import com.dashsync.nb522.ui.SectionCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class DiagnosticViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val diag = CameraDiagnostics(app, c.http)
    val report = MutableStateFlow("")
    val running = MutableStateFlow(false)
    val detection = MutableStateFlow<CameraDetection?>(null)
    val applied = MutableStateFlow(false)

    private fun log(line: String) { report.value = report.value + line + "\n" }

    private fun start(block: suspend () -> Unit) {
        if (running.value) return
        viewModelScope.launch {
            running.value = true
            if (report.value.isEmpty()) log("DashSync 522 v${BuildConfig.VERSION_NAME}")
            runCatching { block() }.onFailure { log("Erreur : ${it.message}") }
            log("")
            running.value = false
        }
    }

    fun wifi() = start {
        applied.value = false
        detection.value = diag.runWifi(c.settings.current, c.secure.get(SecureStore.CAMERA_WIFI_PASSWORD), ::log)
    }

    fun bluetooth() = start { diag.runBluetooth(c.settings.current, ::log) }

    fun apply() {
        val d = detection.value ?: return
        c.settings.update { it.copy(cameraUrl = d.baseUrl, cameraProtocol = d.protocol, cameraFolders = d.folders ?: it.cameraFolders) }
        applied.value = true
    }

    fun clear() { report.value = "" }
}

@Composable
fun DiagnosticScreen(onBack: () -> Unit, vm: DiagnosticViewModel = viewModel()) {
    val report by vm.report.collectAsStateWithLifecycle()
    val running by vm.running.collectAsStateWithLifecycle()
    val detection by vm.detection.collectAsStateWithLifecycle()
    val applied by vm.applied.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val ctx = LocalContext.current

    val wifiPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vm.wifi() }
    val btPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vm.bluetooth() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Diagnostic de connexion") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } },
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionCard("Mode d'emploi") {
                Text(
                    "1. Allumez la caméra et activez son Wi-Fi (menu de la caméra, ou via l'application officielle).\n" +
                        "2. L'application officielle peut rester connectée sur ce téléphone (liaison Bluetooth partagée). Désactivez tout VPN.\n" +
                        "3. Connectez ce téléphone au Wi-Fi de la caméra (ou renseignez son SSID et mot de passe dans Réglages).\n" +
                        "4. Choisissez la caméra dans Réglages › Caméra (Bluetooth), puis lancez « Analyser le Bluetooth » et « Analyser le Wi-Fi ».\n" +
                        "5. Si rien n'est détecté, partagez le rapport.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !running, onClick = {
                    val perms = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
                        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                    wifiPerms.launch(perms)
                }) { Text("Analyser le Wi-Fi") }
                OutlinedButton(enabled = !running, onClick = {
                    val perms = if (Build.VERSION.SDK_INT >= 31)
                        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                    btPerms.launch(perms)
                }) { Text("Analyser le Bluetooth") }
            }
            if (running) LinearProgressIndicator(Modifier.fillMaxWidth())

            detection?.let { d ->
                SectionCard("Caméra détectée") {
                    Text("${d.protocol} sur ${d.baseUrl}${d.folders?.let { " ($it)" } ?: ""} · ${d.files} vidéo(s)")
                    if (applied) Text("Configuration enregistrée. Vous pouvez lancer l'import.", color = MaterialTheme.colorScheme.tertiary)
                    else Button(onClick = vm::apply) { Text("Utiliser cette configuration") }
                }
            }

            if (report.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { clipboard.setText(AnnotatedString(report)) }) { Text("Copier") }
                    OutlinedButton(onClick = {
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, "Diagnostic DashSync 522")
                            .putExtra(Intent.EXTRA_TEXT, report)
                        ctx.startActivity(Intent.createChooser(send, "Partager le rapport"))
                    }) { Text("Partager") }
                    OutlinedButton(enabled = !running, onClick = vm::clear) { Text("Effacer") }
                }
                SelectionContainer {
                    Text(
                        report,
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp,
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    )
                }
            }
        }
    }
}
