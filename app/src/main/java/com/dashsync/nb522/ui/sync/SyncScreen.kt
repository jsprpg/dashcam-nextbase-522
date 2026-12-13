package com.dashsync.nb522.ui.sync

import android.Manifest
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.dashsync.nb522.container
import com.dashsync.nb522.core.Format
import com.dashsync.nb522.sync.WorkKeys
import com.dashsync.nb522.ui.SectionCard
import com.dashsync.nb522.ui.StatLine
import com.dashsync.nb522.ui.UsageBar
import com.dashsync.nb522.ui.theme.Sky
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ClipCounts(val total: Int = 0, val waitingOnCamera: Int = 0, val pendingUpload: Int = 0, val onMega: Int = 0, val localBytes: Long = 0)

data class JobState(val running: Boolean, val message: String?, val progress: Int?, val failed: Boolean)

class SyncViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val wm = WorkManager.getInstance(app)

    val counts = c.dao.observeAll().map { list ->
        ClipCounts(
            total = list.size,
            waitingOnCamera = list.count { it.onCamera && !it.isLocal && !it.isOnMega },
            pendingUpload = list.count { it.isLocal && !it.isOnMega },
            onMega = list.count { it.isOnMega },
            localBytes = list.filter { it.isLocal }.sumOf { it.sizeBytes },
        )
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ClipCounts())

    val account = c.mega.account
    val storage = c.mega.storage
    val settings = c.settings.settings
    val error = MutableStateFlow<String?>(null)

    private fun job(name: String) = wm.getWorkInfosForUniqueWorkFlow(name).map { infos ->
        val info = infos.lastOrNull() ?: return@map null
        val running = info.state == WorkInfo.State.RUNNING || info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.BLOCKED
        val data = if (running) info.progress else info.outputData
        JobState(
            running = running,
            message = data.getString(WorkKeys.MESSAGE) ?: when (info.state) {
                WorkInfo.State.ENQUEUED -> "En attente (réseau requis)…"
                WorkInfo.State.CANCELLED -> "Annulé"
                else -> null
            },
            progress = data.getInt(WorkKeys.PROGRESS, -1).takeIf { it >= 0 && running },
            failed = info.state == WorkInfo.State.FAILED,
        )
    }

    val importJob = job(WorkKeys.UNIQUE_IMPORT).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val uploadJob = job(WorkKeys.UNIQUE_UPLOAD).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun importCamera() = c.scheduler.enqueueCameraImport()
    fun cancelImport() = c.scheduler.cancelImport()
    fun cancelUpload() = c.scheduler.cancelUpload()

    fun importSd(uri: Uri) {
        getApplication<Application>().contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        c.scheduler.enqueueSdImport(uri)
    }

    fun uploadNow() = c.scheduler.enqueueUpload()

    fun refreshMega() {
        if (!c.mega.isLoggedIn) return
        viewModelScope.launch {
            error.value = null
            runCatching { c.mega.refresh() }.onFailure { error.value = it.message }
        }
    }
}

@Composable
fun SyncScreen(onLogin: () -> Unit, vm: SyncViewModel = viewModel()) {
    val counts by vm.counts.collectAsStateWithLifecycle()
    val account by vm.account.collectAsStateWithLifecycle()
    val storage by vm.storage.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val importJob by vm.importJob.collectAsStateWithLifecycle()
    val uploadJob by vm.uploadJob.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val ctx = LocalContext.current

    LaunchedEffect(account) { vm.refreshMega() }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.importCamera()
    }
    val pickSd = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.importSd(uri)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("DashSync 522", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(
            "Récupère les vidéos de la dashcam et les sauvegarde sur MEGA.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SectionCard("1 · Récupérer depuis la caméra") {
            Text(
                if (settings.btAddress.isNotBlank())
                    "Connexion Bluetooth à « ${settings.btName} », puis au Wi-Fi de la caméra" +
                        (if (settings.cameraSsid.isBlank()) " (le téléphone doit déjà y être connecté)." else " « ${settings.cameraSsid} ».")
                else if (settings.cameraSsid.isBlank())
                    "Connectez le téléphone au Wi-Fi de la caméra (mode Wi-Fi activé sur la 522GW), puis lancez l'import. " +
                        "Vous pouvez aussi renseigner le nom du réseau dans Réglages pour une connexion automatique."
                else "Le téléphone se connectera au Wi-Fi « ${settings.cameraSsid} » le temps de l'import.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            JobView(importJob)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (importJob?.running == true) {
                    OutlinedButton(onClick = vm::cancelImport) { Text("Arrêter") }
                } else {
                    Button(onClick = {
                        val perms = buildList {
                            if (Build.VERSION.SDK_INT >= 33) {
                                add(Manifest.permission.POST_NOTIFICATIONS); add(Manifest.permission.NEARBY_WIFI_DEVICES)
                            } else if (settings.cameraSsid.isNotBlank()) add(Manifest.permission.ACCESS_FINE_LOCATION)
                            if (settings.btAddress.isNotBlank() && Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
                        }
                        if (perms.isEmpty()) vm.importCamera() else permissions.launch(perms.toTypedArray())
                    }) { Text("Importer (Wi-Fi)") }
                    OutlinedButton(onClick = { pickSd.launch(null) }) { Text("Depuis carte SD") }
                }
            }
            StatLine("Clips sur la caméra non importés", counts.waitingOnCamera.toString())
        }

        SectionCard("2 · Sauvegarder sur MEGA") {
            if (account == null) {
                Text("Aucun compte MEGA connecté.", style = MaterialTheme.typography.bodyMedium)
                Button(onClick = onLogin) { Text("Se connecter à MEGA") }
            } else {
                Text("Compte : $account", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                JobView(uploadJob)
                StatLine("En attente d'envoi", "${counts.pendingUpload} clip(s) · ${Format.bytes(counts.localBytes)} en local")
                StatLine("Sauvegardés sur MEGA", "${counts.onMega} clip(s)")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (uploadJob?.running == true) OutlinedButton(onClick = vm::cancelUpload) { Text("Arrêter") }
                    else Button(onClick = vm::uploadNow, enabled = counts.pendingUpload > 0) { Text("Envoyer maintenant") }
                    TextButton(onClick = vm::refreshMega) { Text("Actualiser") }
                }
                if (settings.wifiOnlyUpload) {
                    Text("Envoi uniquement en Wi-Fi (modifiable dans Réglages).", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }

        storage?.let { s ->
            SectionCard("Stockage MEGA") {
                UsageBar(
                    "Vidéos de la dashcam (plafond défini)", s.folderUsed, s.cap,
                    "${Format.bytes(s.folderUsed)} / ${Format.bytes(s.cap)}", Sky,
                )
                UsageBar(
                    "Compte MEGA complet", s.accountUsed, s.accountTotal,
                    "${Format.bytes(s.accountUsed)} / ${Format.bytes(s.accountTotal)}",
                )
                Text(
                    "${s.fileCount} vidéo(s) dans « ${settings.megaFolder} ». " +
                        if (settings.quotaPolicy.name == "DELETE_OLDEST") "Les plus anciennes sont supprimées quand le plafond est atteint."
                        else "Les envois s'arrêtent quand le plafond est atteint.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun JobView(job: JobState?) {
    if (job == null) return
    if (job.running) {
        if (job.progress != null) LinearProgressIndicator(progress = { job.progress / 100f }, modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    job.message?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            color = if (job.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
