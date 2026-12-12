package com.dashsync.nb522.ui.trips

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dashsync.nb522.container
import com.dashsync.nb522.core.Channel
import com.dashsync.nb522.core.Format
import com.dashsync.nb522.core.Trip
import com.dashsync.nb522.core.TripBuilder
import com.dashsync.nb522.data.db.ClipEntity
import com.dashsync.nb522.ui.Badge
import com.dashsync.nb522.ui.theme.Ok
import com.dashsync.nb522.ui.theme.Signal
import com.dashsync.nb522.ui.theme.Sky
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class TripRow(
    val trip: Trip<ClipEntity>,
    val local: Int,
    val mega: Int,
    val unavailable: Int,
    val gps: Boolean,
    val protected: Boolean,
    val bytes: Long,
)

class TripsViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    val channel = MutableStateFlow(Channel.FRONT)
    val refreshing = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)

    val trips = combine(c.dao.observeAll(), c.settings.settings, channel) { clips, s, ch ->
        TripBuilder.build(clips, s.clipLengthMs, s.tripGapMs)
            .filter { it.channel == ch }
            .map { t ->
                TripRow(
                    trip = t,
                    local = t.clips.count { it.isLocal },
                    mega = t.clips.count { it.isOnMega },
                    unavailable = t.clips.count { !it.isLocal && !it.isOnMega },
                    gps = t.clips.any { it.hasGps },
                    protected = t.clips.any { it.isProtected },
                    bytes = t.clips.sumOf { it.sizeBytes },
                )
            }
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun refresh() {
        viewModelScope.launch {
            refreshing.value = true
            message.value = null
            if (c.mega.isLoggedIn) runCatching { c.mega.refresh() }.onFailure { message.value = it.message }
            refreshing.value = false
        }
    }
}

@Composable
fun TripsScreen(onOpen: (String) -> Unit, vm: TripsViewModel = viewModel()) {
    val trips by vm.trips.collectAsStateWithLifecycle()
    val channel by vm.channel.collectAsStateWithLifecycle()
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)) {
            Text("Trajets", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                FilterChip(selected = channel == Channel.FRONT, onClick = { vm.channel.value = Channel.FRONT }, label = { Text("Caméra avant") })
                FilterChip(selected = channel == Channel.REAR, onClick = { vm.channel.value = Channel.REAR }, label = { Text("Caméra arrière") })
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
        PullToRefreshBox(isRefreshing = refreshing, onRefresh = vm::refresh, modifier = Modifier.fillMaxSize()) {
            if (trips.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "Aucun trajet pour l'instant.\nImportez des vidéos depuis la caméra ou tirez pour actualiser depuis MEGA.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                val grouped = trips.groupBy { Format.day(it.trip.startMs) }
                LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    grouped.forEach { (day, rows) ->
                        item(key = "h_$day") {
                            Text(day, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 8.dp))
                        }
                        items(rows, key = { it.trip.id }) { row -> TripCard(row) { onOpen(row.trip.id) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun TripCard(row: TripRow, onClick: () -> Unit) {
    val t = row.trip
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("${Format.time(t.startMs)} → ${Format.time(t.endMs)}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(Format.duration(t.durationMs), style = MaterialTheme.typography.bodyMedium)
            }
            Text("${t.clips.size} clip(s) · ${Format.bytes(row.bytes)}", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            ClipStrip(row)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (row.local > 0) Badge("Local ${row.local}", Ok)
                if (row.mega > 0) Badge("MEGA ${row.mega}", Sky)
                if (row.unavailable > 0) Badge("Sur caméra ${row.unavailable}", MaterialTheme.colorScheme.outline)
                if (row.gps) Badge("GPS", Sky)
                if (row.protected) Badge("Protégé", Signal)
            }
        }
    }
}

/** Frise des clips du trajet, alignés sur l'axe du temps (les trous apparaissent). */
@Composable
private fun ClipStrip(row: TripRow) {
    val t = row.trip
    val okColor = Ok
    val megaColor = Sky
    val missing = MaterialTheme.colorScheme.outlineVariant
    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(10.dp)) {
        val span = (t.endMs - t.startMs).coerceAtLeast(1)
        t.clips.forEach { c ->
            val x0 = (c.startTimeMs - t.startMs).toFloat() / span * size.width
            val end = c.startTimeMs + (c.durationMs ?: 60_000)
            val x1 = ((end - t.startMs).toFloat() / span * size.width).coerceAtMost(size.width)
            drawRoundRect(
                color = when { c.isLocal -> okColor; c.isOnMega -> megaColor; else -> missing },
                topLeft = androidx.compose.ui.geometry.Offset(x0, 0f),
                size = androidx.compose.ui.geometry.Size((x1 - x0 - 2f).coerceAtLeast(2f), size.height),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(3f, 3f),
            )
        }
    }
}
