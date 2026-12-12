package com.dashsync.nb522.ui.player

import android.app.Application
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.dashsync.nb522.container
import com.dashsync.nb522.core.Format
import com.dashsync.nb522.core.Trip
import com.dashsync.nb522.core.TripBuilder
import com.dashsync.nb522.data.db.ClipEntity
import com.dashsync.nb522.mega.RoutingDataSource
import com.dashsync.nb522.ui.theme.Ok
import com.dashsync.nb522.ui.theme.Signal
import com.dashsync.nb522.ui.theme.Sky
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.cos

/** Point GPS replacé sur l'axe de temps absolu du trajet (heure de la vidéo). */
data class TrackPoint(val absMs: Long, val lat: Double, val lon: Double, val speedKmh: Float)

data class PlayerUi(
    val trip: Trip<ClipEntity>? = null,
    /** Clips réellement lisibles (local ou MEGA), dans l'ordre de la playlist. */
    val playable: List<ClipEntity> = emptyList(),
    val track: List<TrackPoint> = emptyList(),
    val defaultClipMs: Long = 60_000,
    val error: String? = null,
)

class PlayerViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    val ui = MutableStateFlow(PlayerUi())

    val player: ExoPlayer = ExoPlayer.Builder(app)
        .setMediaSourceFactory(DefaultMediaSourceFactory(RoutingDataSource.Factory(app, c.http) { c.mega.streamInfo(it) }))
        .build()
        .apply {
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) rememberDuration()
                }
                override fun onPlayerError(error: PlaybackException) {
                    ui.value = ui.value.copy(error = "Lecture impossible : ${error.cause?.message ?: error.errorCodeName}")
                }
            })
        }

    private var loadedId: String? = null

    fun load(tripId: String) {
        if (loadedId == tripId) return
        loadedId = tripId
        viewModelScope.launch {
            val s = c.settings.current
            val (trip, playable, track) = withContext(Dispatchers.IO) {
                val trip = TripBuilder.build(c.dao.all(), s.clipLengthMs, s.tripGapMs).firstOrNull { it.id == tripId }
                    ?: return@withContext Triple(null, emptyList(), emptyList())
                val playable = trip.clips.filter { it.isLocal || it.isOnMega }
                val track = trip.clips.flatMap { clip ->
                    val pts = c.gps.load(clip.name)
                    val t0 = pts.firstOrNull()?.timeMs ?: 0
                    pts.map { TrackPoint(clip.startTimeMs + (it.timeMs - t0), it.lat, it.lon, it.speedKmh) }
                }.sortedBy { it.absMs }
                Triple(trip, playable, track)
            }
            if (trip == null) {
                ui.value = PlayerUi(error = "Trajet introuvable")
                return@launch
            }
            ui.value = PlayerUi(trip, playable, track, s.clipLengthMs,
                error = if (playable.isEmpty()) "Aucun clip de ce trajet n'est disponible en local ou sur MEGA" else null)
            player.setMediaItems(playable.map { clip ->
                val uri = clip.localFile?.let(Uri::fromFile) ?: Uri.parse("mega://${clip.megaHandle}")
                MediaItem.Builder().setUri(uri).setMediaId(clip.name).build()
            })
            player.prepare()
            player.playWhenReady = true
        }
    }

    /** Mémorise la durée réelle d'un clip pour un alignement exact des trajets. */
    private fun rememberDuration() {
        val clip = ui.value.playable.getOrNull(player.currentMediaItemIndex) ?: return
        val d = player.duration
        if (d <= 0 || clip.durationMs == d) return
        viewModelScope.launch(Dispatchers.IO) { c.dao.get(clip.name)?.let { c.dao.upsert(it.copy(durationMs = d)) } }
    }

    fun currentAbsTime(): Long? {
        val clip = ui.value.playable.getOrNull(player.currentMediaItemIndex) ?: return null
        return clip.startTimeMs + player.currentPosition.coerceAtLeast(0)
    }

    fun seekAbs(absMs: Long) {
        val u = ui.value
        val t = u.trip ?: return
        if (u.playable.isEmpty()) return
        val sub = t.copy(clips = u.playable)
        val (index, pos) = TripBuilder.locate(sub, absMs, u.defaultClipMs)
        player.seekTo(index, pos)
    }

    fun seekClip(index: Int) = player.seekTo(index, 0)

    fun setSpeed(speed: Float) = player.setPlaybackSpeed(speed)

    override fun onCleared() {
        player.release()
    }
}

@Composable
fun PlayerScreen(tripId: String, onBack: () -> Unit, vm: PlayerViewModel = viewModel()) {
    LaunchedEffect(tripId) { vm.load(tripId) }
    val ui by vm.ui.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    var speed by remember { mutableFloatStateOf(1f) }

    LaunchedEffect(ui.trip) {
        while (true) {
            vm.currentAbsTime()?.let { now = it }
            delay(250)
        }
    }
    DisposableEffect(Unit) { onDispose { vm.player.pause() } }

    val trip = ui.trip
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(trip?.let { Format.day(it.startMs) } ?: "Trajet", style = MaterialTheme.typography.titleMedium)
                        trip?.let {
                            Text("${Format.time(it.startMs)} → ${Format.time(it.endMs)} · ${it.clips.size} clips",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } },
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AndroidView(
                factory = { ctx -> PlayerView(ctx).apply { player = vm.player; setShowNextButton(true); setShowPreviousButton(true) } },
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black),
            )
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (trip != null) {
                    val point = nearest(ui.track, now)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                        Text(if (now > 0) Format.timeSec(now) else "--:--:--",
                            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        point?.let { Text("${it.speedKmh.toInt()} km/h", style = MaterialTheme.typography.titleLarge, color = Sky) }
                    }

                    // Curseur sur la durée totale du trajet : les clips sont alignés sur l'heure réelle.
                    val span = (trip.endMs - trip.startMs).coerceAtLeast(1).toFloat()
                    val fraction = ((now - trip.startMs) / span).coerceIn(0f, 1f)
                    Slider(
                        value = if (dragging) dragValue else fraction,
                        onValueChange = { dragging = true; dragValue = it },
                        onValueChangeFinished = {
                            vm.seekAbs(trip.startMs + (dragValue * span).toLong())
                            dragging = false
                        },
                    )
                    TripTimeline(trip, ui.defaultClipMs, if (dragging) dragValue else fraction)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(Format.time(trip.startMs), style = MaterialTheme.typography.labelSmall)
                        Text(Format.duration(trip.durationMs), style = MaterialTheme.typography.labelSmall)
                        Text(Format.time(trip.endMs), style = MaterialTheme.typography.labelSmall)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(1f, 2f, 4f, 8f).forEach { s ->
                            FilterChip(selected = speed == s, onClick = { speed = s; vm.setSpeed(s) }, label = { Text("×${s.toInt()}") })
                        }
                    }

                    if (ui.track.size >= 2) {
                        Text("Trajectoire GPS", style = MaterialTheme.typography.titleSmall)
                        GpsMap(ui.track, point)
                    } else {
                        Text(
                            "Pas de trace GPS pour ce trajet (elle est extraite lors de l'import des clips sur le téléphone).",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Text("Clips", style = MaterialTheme.typography.titleSmall)
                    trip.clips.forEach { clip ->
                        val index = ui.playable.indexOf(clip)
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = index >= 0) { vm.seekClip(index) }
                                .padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("${Format.timeSec(clip.startTimeMs)}  ${clip.name}", style = MaterialTheme.typography.bodySmall)
                            Text(
                                when { clip.isLocal -> "local"; clip.isOnMega -> "MEGA"; else -> "sur caméra" },
                                style = MaterialTheme.typography.labelSmall,
                                color = when { clip.isLocal -> Ok; clip.isOnMega -> Sky; else -> MaterialTheme.colorScheme.outline },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun nearest(track: List<TrackPoint>, t: Long): TrackPoint? {
    if (track.isEmpty() || t <= 0) return null
    var lo = 0
    var hi = track.lastIndex
    while (lo < hi) {
        val mid = (lo + hi) / 2
        if (track[mid].absMs < t) lo = mid + 1 else hi = mid
    }
    val p = track[lo]
    return if (kotlin.math.abs(p.absMs - t) < 5_000) p else null
}

@Composable
private fun TripTimeline(trip: Trip<ClipEntity>, defaultClipMs: Long, playhead: Float) {
    val missing = MaterialTheme.colorScheme.outlineVariant
    val head = MaterialTheme.colorScheme.onSurface
    Canvas(Modifier.fillMaxWidth().height(14.dp)) {
        val span = (trip.endMs - trip.startMs).coerceAtLeast(1).toFloat()
        trip.clips.forEach { c ->
            val x0 = (c.startTimeMs - trip.startMs) / span * size.width
            val x1 = ((TripBuilder.clipEnd(c, defaultClipMs) - trip.startMs) / span * size.width).coerceAtMost(size.width)
            drawRoundRect(
                color = when { c.isLocal -> Ok; c.isOnMega -> Sky; else -> missing },
                topLeft = Offset(x0, 2f),
                size = Size((x1 - x0 - 1.5f).coerceAtLeast(2f), size.height - 4f),
                cornerRadius = CornerRadius(3f, 3f),
            )
        }
        val x = playhead * size.width
        drawLine(head, Offset(x, 0f), Offset(x, size.height), strokeWidth = 3f)
    }
}

/** Tracé de la trajectoire (projection équirectangulaire locale), avec la position courante. */
@Composable
private fun GpsMap(track: List<TrackPoint>, current: TrackPoint?) {
    val bg = MaterialTheme.colorScheme.surfaceContainer
    Canvas(Modifier.fillMaxWidth().aspectRatio(1.4f).clip(RoundedCornerShape(14.dp)).background(bg)) {
        val meanLat = track.map { it.lat }.average()
        val k = cos(Math.toRadians(meanLat))
        val xs = track.map { it.lon * k }
        val ys = track.map { it.lat }
        val minX = xs.min(); val maxX = xs.max(); val minY = ys.min(); val maxY = ys.max()
        val pad = 24f
        val spanX = (maxX - minX).coerceAtLeast(1e-6)
        val spanY = (maxY - minY).coerceAtLeast(1e-6)
        val scale = minOf((size.width - 2 * pad) / spanX, (size.height - 2 * pad) / spanY)
        val offX = (size.width - spanX * scale) / 2
        val offY = (size.height - spanY * scale) / 2
        fun proj(lat: Double, lon: Double) = Offset(
            (offX + (lon * k - minX) * scale).toFloat(),
            (size.height - offY - (lat - minY) * scale).toFloat(),
        )
        val path = Path()
        track.forEachIndexed { i, p ->
            val o = proj(p.lat, p.lon)
            if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
        }
        drawPath(path, Sky, style = Stroke(width = 6f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(Ok, 9f, proj(track.first().lat, track.first().lon))
        drawCircle(Color.White, 9f, proj(track.last().lat, track.last().lon))
        current?.let {
            val o = proj(it.lat, it.lon)
            drawCircle(Signal.copy(alpha = 0.3f), 22f, o)
            drawCircle(Signal, 11f, o)
        }
    }
}
