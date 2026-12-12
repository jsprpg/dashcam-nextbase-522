package com.dashsync.nb522.ui.login

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dashsync.nb522.container
import com.dashsync.nb522.mega.MfaRequiredException
import com.dashsync.nb522.ui.SectionCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

data class LoginUi(val busy: Boolean = false, val needMfa: Boolean = false, val error: String? = null, val done: Boolean = false)

class LoginViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    val ui = MutableStateFlow(LoginUi())

    fun login(email: String, password: String, mfa: String) {
        if (email.isBlank() || password.isEmpty()) {
            ui.value = ui.value.copy(error = "Renseignez l'e-mail et le mot de passe")
            return
        }
        viewModelScope.launch {
            ui.value = ui.value.copy(busy = true, error = null)
            ui.value = try {
                c.mega.login(email, password, mfa.ifBlank { null })
                c.mega.runCatching { refresh() }
                if (c.dao.pendingUploads().isNotEmpty()) c.scheduler.enqueueUpload()
                LoginUi(done = true)
            } catch (e: MfaRequiredException) {
                LoginUi(needMfa = true, error = if (ui.value.needMfa) "Code 2FA incorrect" else null)
            } catch (e: Exception) {
                ui.value.copy(busy = false, error = e.message ?: "Connexion impossible")
            }
        }
    }
}

@Composable
fun LoginScreen(onDone: () -> Unit, vm: LoginViewModel = viewModel()) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") } // jamais sauvegardé dans l'état de l'activité
    var mfa by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(ui.done) { if (ui.done) { password = ""; onDone() } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Connexion à MEGA") },
                navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } },
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SectionCard("Connexion sécurisée") {
                Icon(Icons.Filled.Lock, null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    "MEGA ne propose pas de connexion OAuth pour les applications tierces : la connexion utilise le " +
                        "protocole chiffré de bout en bout de MEGA. Votre mot de passe sert uniquement, sur ce téléphone, à " +
                        "dériver vos clés ; il n'est jamais enregistré ni envoyé en clair. Seule la session est conservée, " +
                        "chiffrée par l'Android Keystore. La double authentification (2FA) est prise en charge.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedTextField(
                value = email, onValueChange = { email = it }, label = { Text("E-mail MEGA") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password, onValueChange = { password = it }, label = { Text("Mot de passe") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
            )
            if (ui.needMfa) {
                OutlinedTextField(
                    value = mfa, onValueChange = { mfa = it.filter(Char::isDigit).take(6) },
                    label = { Text("Code de double authentification") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth(),
                )
            }
            ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = { vm.login(email, password, mfa) }, enabled = !ui.busy, modifier = Modifier.fillMaxWidth()) {
                if (ui.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Se connecter")
            }
            if (ui.busy) {
                Text("Dérivation des clés en cours (quelques secondes)…", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
