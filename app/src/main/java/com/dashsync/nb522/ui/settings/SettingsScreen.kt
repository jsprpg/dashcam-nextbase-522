package com.dashsync.nb522.ui.settings

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dashsync.nb522.camera.CameraNetwork
import com.dashsync.nb522.container
import com.dashsync.nb522.data.secure.SecureStore
import com.dashsync.nb522.data.settings.AppSettings
import com.dashsync.nb522.data.settings.CameraProtocol
import com.dashsync.nb522.data.settings.QuotaPolicy
import com.dashsync.nb522.ui.SectionCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

class SettingsViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    val settings = c.settings.settings
    val account = c.mega.account
    val testResult = MutableStateFlow<String?>(null)

    fun update(t: (AppSettings) -> AppSettings) {
        val before = c.settings.current
        c.settings.update(t)
        if (before.wifiOnlyUpload != c.settings.current.wifiOnlyUpload) c.scheduler.schedulePeriodicUpload()
    }

    fun wifiPassword(): String = c.secure.get(SecureStore.CAMERA_WIFI_PASSWORD).orEmpty()
    fun setWifiPassword(v: String) = c.secure.put(SecureStore.CAMERA_WIFI_PASSWORD, v.ifEmpty { null })

    fun testCamera() {
        viewModelScope.launch {
            testResult.value = "Test en cours…"
            val s = c.settings.current
            val net = CameraNetwork(getApplication())
            testResult.value = runCatching {
                net.acquire(s.cameraSsid, wifiPassword()).use { lease ->
                    val files = net.resolveSource(s, net.httpFor(c.http, lease.network), lease.network) { url -> c.settings.update { it.copy(cameraUrl = url) } }.list()
                    "Caméra joignable : ${files.size} vidéo(s) trouvée(s) (${files.count { it.isProtected }} protégée(s))"
                }
            }.getOrElse { "Échec : ${it.message}" }
        }
    }

    fun logout() = viewModelScope.launch { c.mega.logout() }
}

@Composable
fun SettingsScreen(onLogin: () -> Unit, onDiagnostic: () -> Unit, vm: SettingsViewModel = viewModel()) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val account by vm.account.collectAsStateWithLifecycle()
    val test by vm.testResult.collectAsStateWithLifecycle()
    var wifiPwd by remember { mutableStateOf(vm.wifiPassword()) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Réglages", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)

        BluetoothCameraSection()

        SectionCard("Compte MEGA") {
            if (account == null) {
                Text("Non connecté", style = MaterialTheme.typography.bodyMedium)
                Button(onClick = onLogin) { Text("Se connecter") }
            } else {
                Text("Connecté : $account", style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { vm.logout() }) { Text("Se déconnecter") }
            }
            OutlinedTextField(
                value = s.megaFolder, onValueChange = { v -> vm.update { it.copy(megaFolder = v) } },
                label = { Text("Dossier MEGA de destination") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
        }

        SectionCard("Stockage maximum sur MEGA") {
            Text(
                "${String.format(Locale.FRENCH, "%.0f", s.megaMaxGb)} Go réservés aux vidéos de la dashcam",
                style = MaterialTheme.typography.titleSmall,
            )
            Slider(
                value = s.megaMaxGb.toFloat().coerceIn(1f, 500f),
                onValueChange = { v -> vm.update { it.copy(megaMaxGb = v.toDouble().let(Math::round).toDouble()) } },
                valueRange = 1f..500f,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(5.0, 20.0, 50.0, 200.0).forEach { gb ->
                    FilterChip(selected = s.megaMaxGb == gb, onClick = { vm.update { it.copy(megaMaxGb = gb) } },
                        label = { Text("${gb.toInt()} Go") })
                }
            }
            Text("Quand le plafond est atteint :", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = s.quotaPolicy == QuotaPolicy.DELETE_OLDEST,
                    onClick = { vm.update { it.copy(quotaPolicy = QuotaPolicy.DELETE_OLDEST) } },
                    label = { Text("Supprimer les plus anciennes") })
                FilterChip(selected = s.quotaPolicy == QuotaPolicy.STOP,
                    onClick = { vm.update { it.copy(quotaPolicy = QuotaPolicy.STOP) } },
                    label = { Text("Arrêter l'envoi") })
            }
            SwitchRow("Ne jamais supprimer les clips protégés", s.keepProtected) { v -> vm.update { it.copy(keepProtected = v) } }
            Text(
                "Le quota réel du compte MEGA est aussi respecté : l'envoi libère de la place ou s'arrête si le compte est plein.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard("Envoi") {
            SwitchRow("Envoyer automatiquement après import", s.autoUpload) { v -> vm.update { it.copy(autoUpload = v) } }
            SwitchRow("Envoyer uniquement en Wi-Fi", s.wifiOnlyUpload) { v -> vm.update { it.copy(wifiOnlyUpload = v) } }
            SwitchRow("Supprimer la copie locale après envoi", s.deleteLocalAfterUpload) { v -> vm.update { it.copy(deleteLocalAfterUpload = v) } }
        }

        SectionCard("Caméra (Wi-Fi)") {
            OutlinedTextField(
                value = s.cameraSsid, onValueChange = { v -> vm.update { it.copy(cameraSsid = v) } },
                label = { Text("Nom du Wi-Fi de la caméra (SSID, facultatif)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            WifiPickerButton { ssid -> vm.update { it.copy(cameraSsid = ssid) } }
            OutlinedTextField(
                value = wifiPwd, onValueChange = { wifiPwd = it; vm.setWifiPassword(it) },
                label = { Text("Mot de passe Wi-Fi de la caméra") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = s.cameraUrl, onValueChange = { v -> vm.update { it.copy(cameraUrl = v) } },
                label = { Text("Adresse de la caméra") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            Text("Protocole de listage", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = s.cameraProtocol == CameraProtocol.NOVATEK,
                    onClick = { vm.update { it.copy(cameraProtocol = CameraProtocol.NOVATEK) } }, label = { Text("API Novatek") })
                FilterChip(selected = s.cameraProtocol == CameraProtocol.HTML_INDEX,
                    onClick = { vm.update { it.copy(cameraProtocol = CameraProtocol.HTML_INDEX) } }, label = { Text("Listing HTTP") })
            }
            if (s.cameraProtocol == CameraProtocol.HTML_INDEX) {
                OutlinedTextField(
                    value = s.cameraFolders, onValueChange = { v -> vm.update { it.copy(cameraFolders = v) } },
                    label = { Text("Dossiers à explorer (séparés par des virgules)") }, modifier = Modifier.fillMaxWidth(),
                )
            }
            SwitchRow("Importer uniquement les clips protégés", s.protectedOnly) { v -> vm.update { it.copy(protectedOnly = v) } }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = vm::testCamera) { Text("Tester la connexion") }
                Button(onClick = onDiagnostic) { Text("Diagnostic") }
            }
            test?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }

        SectionCard("Trajets") {
            Text("Durée d'un clip sur la caméra", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(60, 120, 180).forEach { sec ->
                    FilterChip(selected = s.clipLengthSec == sec, onClick = { vm.update { it.copy(clipLengthSec = sec) } },
                        label = { Text("${sec / 60} min") })
                }
            }
            Text("Nouveau trajet après une pause de ${s.tripGapMin} min", style = MaterialTheme.typography.bodyMedium)
            Slider(
                value = s.tripGapMin.toFloat(), valueRange = 1f..60f,
                onValueChange = { v -> vm.update { it.copy(tripGapMin = v.toInt()) } },
            )
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
