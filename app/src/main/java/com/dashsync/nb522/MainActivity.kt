package com.dashsync.nb522

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.dashsync.nb522.ui.login.LoginScreen
import com.dashsync.nb522.ui.player.PlayerScreen
import com.dashsync.nb522.ui.settings.DiagnosticScreen
import com.dashsync.nb522.ui.settings.SettingsScreen
import com.dashsync.nb522.ui.sync.SyncScreen
import com.dashsync.nb522.ui.theme.DashSyncTheme
import com.dashsync.nb522.ui.trips.TripsScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { DashSyncTheme { AppNav() } }
    }
}

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("sync", "Synchro", Icons.Filled.Refresh),
    Tab("trips", "Trajets", Icons.Filled.PlayArrow),
    Tab("settings", "Réglages", Icons.Filled.Settings),
)

@Composable
private fun AppNav() {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val showBar = tabs.any { it.route == route }
    Scaffold(
        bottomBar = {
            if (showBar) NavigationBar {
                tabs.forEach { tab ->
                    NavigationBarItem(
                        selected = route == tab.route,
                        onClick = {
                            nav.navigate(tab.route) {
                                popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(tab.icon, contentDescription = null) },
                        label = { Text(tab.label) },
                    )
                }
            }
        }
    ) { padding ->
        NavHost(nav, startDestination = "sync", modifier = Modifier.padding(padding)) {
            composable("sync") { SyncScreen(onLogin = { nav.navigate("login") }) }
            composable("trips") { TripsScreen(onOpen = { id -> nav.navigate("player/$id") }) }
            composable("settings") { SettingsScreen(onLogin = { nav.navigate("login") }, onDiagnostic = { nav.navigate("diagnostic") }) }
            composable("diagnostic") { DiagnosticScreen(onBack = { nav.popBackStack() }) }
            composable("login") { LoginScreen(onDone = { nav.popBackStack() }) }
            composable("player/{tripId}", arguments = listOf(navArgument("tripId") { type = NavType.StringType })) {
                PlayerScreen(tripId = it.arguments?.getString("tripId").orEmpty(), onBack = { nav.popBackStack() })
            }
        }
    }
}
