package com.dashsync.nb522.ui.settings

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dashsync.nb522.camera.BluetoothCamera
import com.dashsync.nb522.camera.BtDevice
import com.dashsync.nb522.camera.WifiAp
import com.dashsync.nb522.camera.WifiScanner
import com.dashsync.nb522.container
import com.dashsync.nb522.ui.SectionCard
import com.dashsync.nb522.ui.theme.Signal
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class BluetoothPickerViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val bt = BluetoothCamera(app)
    val settings = c.settings.settings
    val open = MutableStateFlow(false)
    val devices = MutableStateFlow<List<BtDevice>>(emptyList())
    val error = MutableStateFlow<String?>(null)
    private var job: Job? = null

    fun start() {
        error.value = null
        if (!bt.isEnabled) {
            error.value = "Le Bluetooth du téléphone est désactivé."
            return
        }
        open.value = true
        job?.cancel()
        job = viewModelScope.launch {
            runCatching { bt.scan().collect { devices.value = it } }
                .onFailure { error.value = "Recherche impossible : ${it.message}" }
        }
    }

    fun stop() {
        job?.cancel()
        open.value = false
    }

    fun select(d: BtDevice) {
        c.settings.update { it.copy(btAddress = d.address, btName = d.name ?: d.address) }
        stop()
    }

    fun forget() = c.settings.update { it.copy(btAddress = "", btName = "") }

    override fun onCleared() { job?.cancel() }
}

/** Section Réglages : choix de la caméra parmi les appareils Bluetooth. */
@Composable
fun BluetoothCameraSection(vm: BluetoothPickerViewModel = viewModel()) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val open by vm.open.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) vm.start()
        else vm.error.value = "Autorisation Bluetooth refusée : impossible de rechercher la caméra."
    }

    SectionCard("Caméra (Bluetooth)") {
        if (s.btAddress.isBlank()) {
            Text(
                "Choisissez votre Nextbase dans la liste des appareils Bluetooth. L'application s'y connectera " +
                    "au début de chaque import, avant de passer au Wi-Fi de la caméra.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text("Caméra choisie : ${s.btName}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(s.btAddress, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val p = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                perms.launch(p)
            }) { Text(if (s.btAddress.isBlank()) "Choisir l'appareil" else "Changer") }
            if (s.btAddress.isNotBlank()) OutlinedButton(onClick = vm::forget) { Text("Oublier") }
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }) { Text("Ouvrir les réglages Bluetooth") }
        }
    }

    if (open) {
        val devices by vm.devices.collectAsStateWithLifecycle()
        AlertDialog(
            onDismissRequest = vm::stop,
            title = { Text("Choisir la caméra") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Caméra allumée, à proximité. Une caméra déjà connectée à l'application officielle apparaît comme « appairé ».",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (devices.isEmpty()) Text("Recherche des appareils…", style = MaterialTheme.typography.bodyMedium)
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        items(devices, key = { it.address }) { d ->
                            Row(
                                Modifier.fillMaxWidth().clickable { vm.select(d) }.padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        d.name ?: "(appareil sans nom)",
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = if (d.looksLikeCamera) FontWeight.Bold else FontWeight.Normal,
                                        color = if (d.looksLikeCamera) Signal else MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        d.address + (if (d.bonded) " · appairé" else "") + (d.rssi?.let { " · $it dBm" } ?: ""),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (d.looksLikeCamera) Text("Nextbase ?", style = MaterialTheme.typography.labelSmall, color = Signal)
                            }
                            HorizontalDivider()
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = vm::stop) { Text("Annuler") } },
        )
    }
}

/** Bouton « Choisir le réseau » : liste des Wi-Fi visibles, ceux de la caméra en tête. */
@Composable
fun WifiPickerButton(onPick: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var aps by remember { mutableStateOf<List<WifiAp>?>(null) }
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        open = true
        aps = null
        scope.launch { aps = WifiScanner(ctx).scan() }
    }
    OutlinedButton(onClick = {
        perms.launch(
            if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        )
    }) { Text("Choisir le réseau Wi-Fi") }

    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("Wi-Fi de la caméra") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Allumez le Wi-Fi de la caméra. Son réseau s'appelle généralement « Nextbase… ».",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val list = aps
                    if (list == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Recherche des réseaux…")
                    } else if (list.isEmpty()) {
                        Text("Aucun réseau trouvé. Vérifiez que la localisation du téléphone est activée.")
                    } else {
                        LazyColumn(Modifier.heightIn(max = 380.dp)) {
                            items(list, key = { it.ssid }) { ap ->
                                Row(
                                    Modifier.fillMaxWidth().clickable { onPick(ap.ssid); open = false }.padding(vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            ap.ssid,
                                            fontWeight = if (ap.looksLikeCamera) FontWeight.Bold else FontWeight.Normal,
                                            color = if (ap.looksLikeCamera) Signal else MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text("${ap.level} dBm${if (ap.secured) " · protégé" else " · ouvert"}",
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    if (ap.looksLikeCamera) Text("Nextbase ?", style = MaterialTheme.typography.labelSmall, color = Signal)
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Annuler") } },
        )
    }
}
