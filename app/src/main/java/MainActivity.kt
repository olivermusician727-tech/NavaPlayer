@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
package com.example.player
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.*
import kotlinx.coroutines.*
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
  private var controller: ListenableFuture<MediaController>? = null
  private var resumes by mutableIntStateOf(0)
  private val close: () -> Unit = { finishAndRemoveTask() }
  /** Counts files opened from outside, so the UI returns to the main screen. */
  private var opened by mutableIntStateOf(0)
  private fun openFrom(i: Intent?) {
    if (i?.action != Intent.ACTION_VIEW || i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
    val uri = i.data ?: return
    opened++
    if (checkSelfPermission(audioPermission()) == PackageManager.PERMISSION_GRANTED) { pending = null; Audio.open(uri); return }
    val asking = pending != null
    pending = uri
    if (!asking) askAudio.launch(audioPermission())
  }
  /** A file waiting for the answer to the audio permission prompt. */
  private var pending: Uri? = null
  private val askAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
    val uri = pending
    pending = null
    if (uri != null) {
      if (granted) Audio.open(uri)
      else {
        android.widget.Toast.makeText(this, R.string.denied_close, android.widget.Toast.LENGTH_SHORT).show()
        finish()
        return@registerForActivityResult
      }
    }
    askNotifications()
  }
  private fun askNotifications() {
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
      requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
  }
  override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putString("pending", pending?.toString()) }
  override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); openFrom(intent) }
  override fun onResume() { super.onResume(); Calls.register(this); resumes++ }
  override fun onCreate(s: Bundle?) {
    super.onCreate(s); Audio.acquire(this); Sleep.closers += close
    // Not on recreation, or rotating the screen would restart the track.
    pending = s?.getString("pending")?.let(Uri::parse)
    if (s == null) openFrom(intent)
    controller = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlayService::class.java))).buildAsync()
    // Only one permission prompt can be open, so this waits for the audio one.
    if (pending == null) askNotifications()
    setContent { MaterialTheme { Surface { App() } } }
  }
  override fun onDestroy() {
    super.onDestroy()
    Sleep.closers -= close
    controller?.let { MediaController.releaseFuture(it) }
    Audio.drop()
  }

  @Composable fun App() {
    var screen by remember { mutableStateOf("main") }
    var tick by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }
    var dialog by remember { mutableStateOf("") }
    // The invisible suffix makes a repeated message count as a change.
    fun say(t: String) { status = if (status == t) t + "\u200B" else t; }
    var moved by remember { mutableIntStateOf(0) }
    LaunchedEffect(opened) { if (opened > 0) { screen = "main"; dialog = "" } }
    DisposableEffect(Unit) {
      val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) { tick++; if (isPlaying && Audio.announcePlay) { Audio.announcePlay = false; say(tr(R.string.playing)) } }
        override fun onPlayerError(error: PlaybackException) { Audio.announcePlay = false; say(tr(R.string.playback_error, Audio.describe(error))) }
        override fun onRepeatModeChanged(repeatMode: Int) { tick++ }
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) { tick++ }
        override fun onPlaybackStateChanged(playbackState: Int) { moved++; tick++ }
        override fun onTimelineChanged(timeline: Timeline, reason: Int) { moved++ }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { tick++ }
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) { tick++ }
        override fun onTracksChanged(tracks: Tracks) { tick++ }
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) { moved++; tick++ }
      }
      Audio.player.addListener(listener)
      onDispose { Audio.player.removeListener(listener) }
    }
    val parent = mapOf("tags" to "main", "lists" to "menu", "settings" to "menu", "tools" to "menu", "calls" to "settings", "headphone" to "settings", "playback" to "settings", "tts" to "settings", "device" to "playback", "norm" to "playback",
      "step" to "playback", "buttons" to "playback", "transition" to "playback", "balance" to "fx", "playlist_control" to "settings", "help" to "menu")
    var marked by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(screen) { if (screen != "lists") marked = null; if (screen != "files") FileState.selected = emptySet() }
    fun back() {
      if (screen == "files" && FileState.selected.isNotEmpty()) FileState.clearSelection(::say)
      else if (screen == "lists" && marked != null) marked = null
      else screen = parent[screen] ?: "main"
    }
    BackHandler(screen != "main") { back() }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp)) {
      StatusLine({ status }) { status = "" }
      Column(Modifier.weight(1f).fillMaxWidth()) {
        val p = Audio.player
        @Suppress("UNUSED_VARIABLE") val now = tick
        if (screen != "main") Row(Modifier.fillMaxWidth()) {
          Btn(tr(R.string.back)) { back() }
          if (screen == "fx") { Spacer(Modifier.weight(1f)); Btn(tr(R.string.balance)) { screen = "balance" } }
        }
        when (screen) {
          "main" -> {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
              Column { Btn(tr(R.string.menu)) { screen = "menu" }; Btn(tr(R.string.select)) { screen = "files" } }
              val title = p.mediaMetadata.title?.toString() ?: tr(R.string.no_file)
              Text(title, Modifier.weight(1f).padding(8.dp).basicMarquee().semantics { contentDescription = tr(R.string.now_playing, title) })
              Btn(tr(R.string.choose_playlist), shown = tr(R.string.list_short)) { dialog = "choose" }
              Btn(tr(R.string.add_to_playlist), shown = tr(R.string.add_short)) {
                val target = Audio.prefs.getString("list", null)
                if (target != null && Audio.prefs.getBoolean("autoAddPlaylist", false) && json("lists").has(target)) say(addCurrent(target))
                else dialog = "add"
              }
            }
            p.playerError?.let { Text(tr(R.string.playback_error, Audio.describe(it))) }
            Btn(tr(R.string.tags), Modifier.fillMaxWidth().weight(1f, fill = false).height(120.dp)) { screen = "tags" }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
              val pp = PlaybackParameters(Audio.speed, Audio.pitch)
              Btn(if (Audio.dsp.eqOn) tr(R.string.eq_on_label) else tr(R.string.eq), Modifier.weight(1f), shown = if (Audio.dsp.eqOn) tr(R.string.eq) + "*" else tr(R.string.eq)) { screen = "eq" }
              Btn(if (pp.speed != 1f || pp.pitch != 1f) tr(R.string.pitch_on) else tr(R.string.pitch), Modifier.weight(1f), shown = if (pp.speed != 1f || pp.pitch != 1f) tr(R.string.pitch) + "*" else tr(R.string.pitch)) { screen = "ps" }
              Btn(if (Audio.dsp.fxOn) tr(R.string.fx_on_label) else tr(R.string.fx), Modifier.weight(1f), shown = if (Audio.dsp.fxOn) tr(R.string.fx_short) + "*" else tr(R.string.fx_short)) { screen = "fx" }
              Btn(tr(R.string.ab), Modifier.weight(1f)) {
                val pos = p.currentPosition
                if (Audio.b >= 0) { Audio.a = -1; Audio.b = -1; say(tr(R.string.ab_off)) }
                else if (Audio.a < 0) { Audio.a = pos; say(tr(R.string.a_set)) }
                else if (pos > Audio.a) { Audio.b = pos; say(tr(R.string.ab_on)) }
              }
            }
          }
          "tags" -> Column(Modifier.verticalScroll(rememberScrollState())) {
            @Suppress("UNUSED_VARIABLE") val refresh = tick
            val m = p.mediaMetadata; val f = p.audioFormat
            val row = Modifier.fillMaxWidth().padding(16.dp)
            Text(tr(R.string.tags), row.semantics { heading() })
            Text(tr(R.string.tag_title, m.title ?: tr(R.string.unknown)), row)
            Text(tr(R.string.tag_artist, m.artist ?: tr(R.string.unknown)), row)
            Text(tr(R.string.tag_album, m.albumTitle ?: tr(R.string.unknown)), row)
            Text(tr(R.string.tag_genre, m.genre ?: tr(R.string.unknown)), row)
            Text(tr(R.string.tag_duration, time(p.duration)), row)
            Text(tr(R.string.tag_bitrate, f?.bitrate?.takeIf { it > 0 }?.let { tr(R.string.kbps, it / 1000) } ?: tr(R.string.unknown)), row)
            Text(tr(R.string.tag_rate, f?.sampleRate?.takeIf { it > 0 }?.let { tr(R.string.hz, it) } ?: tr(R.string.unknown)), row)
          }
          "files" -> Browser(resumes, ::say) { uris, i ->
            Audio.load(uris, i, true)
            screen = "main"
          }
          "menu" -> {
            Btn(tr(R.string.lists), Modifier.fillMaxWidth()) { screen = "lists" }
            Btn(tr(R.string.tools), Modifier.fillMaxWidth()) { screen = "tools" }
            Btn(tr(R.string.settings), Modifier.fillMaxWidth()) { screen = "settings" }
            Btn(tr(R.string.help), Modifier.fillMaxWidth()) { screen = "help" }
          }
          "lists" -> PlaylistManager(marked, { marked = it }, ::say) { u -> Audio.load(u, 0, true); screen = "main" }
          "tools" -> SleepTimer(::say)
          "playlist_control" -> PlaylistControl(::say)
          "help" -> Help()
          "calls" -> CallSettings(resumes, ::say)
          "headphone" -> HeadphoneSettings(::say)
          "settings" -> {
            Btn(tr(R.string.calls), Modifier.fillMaxWidth()) { screen = "calls" }
            Btn(tr(R.string.headphone), Modifier.fillMaxWidth()) { screen = "headphone" }
            Btn(tr(R.string.playlist_control), Modifier.fillMaxWidth()) { screen = "playlist_control" }
            Btn(tr(R.string.playback_settings), Modifier.fillMaxWidth()) { screen = "playback" }
            Btn(tr(R.string.tts_settings), Modifier.fillMaxWidth()) { screen = "tts" }
          }
          "playback" -> Column(Modifier.verticalScroll(rememberScrollState())) {
            @Suppress("UNUSED_VARIABLE") val r = tick
            Btn(tr(R.string.seek_step_value, Audio.prefs.getInt("step", 10)), Modifier.fillMaxWidth()) { screen = "step" }
            Btn(tr(R.string.buttons_value, if (Audio.prefs.getBoolean("three", false)) 3 else 5), Modifier.fillMaxWidth()) { screen = "buttons" }
            val wrap = Audio.prefs.getBoolean("wrapFolder", false)
            Btn(tr(R.string.wrap_value, if (wrap) tr(R.string.on) else tr(R.string.off)), Modifier.fillMaxWidth()) {
              val next = !wrap
              Audio.prefs.edit().putBoolean("wrapFolder", next).apply()
              tick++
              say(if (next) tr(R.string.on) else tr(R.string.off))
            }
            Btn(tr(R.string.transition_value, TRANSITIONS[Audio.prefs.getInt("mode", 1)]), Modifier.fillMaxWidth()) { screen = "transition" }
            Btn(tr(R.string.device), Modifier.fillMaxWidth()) { screen = "device" }
            Btn(tr(R.string.normalizer), Modifier.fillMaxWidth()) { screen = "norm" }
          }
          "fx" -> SoundEffect(::say)
          "balance" -> AudioBalance(::say)
          "step" -> SeekStepSettings(::say)
          "buttons" -> PlaybackButtonSettings(::say)
          "transition" -> TransitionSettings(::say)
          "device" -> DeviceSettings(::say)
          "tts" -> TtsSettings(::say)
          "eq" -> {
            val d = Audio.dsp
            fun live(i: Int, v: Float) { d.gains = d.gains.copyOf().also { it[i] = v }; tick++ }
            fun keep(i: Int) { Audio.prefs.edit().putFloat("g$i", d.gains[i]).apply() }
            fun set(i: Int, v: Float) { live(i, v); keep(i) }
            Row {
              Btn(tr(R.string.more), Modifier.weight(1f)) { dialog = "presets" }
              Btn(tr(R.string.save), Modifier.weight(1f)) { dialog = "save" }
            }
            if (dialog == "presets" || dialog == "save") PresetDialog(dialog == "save", { g -> g.forEachIndexed { i, v -> set(i, v) } }, ::say) { dialog = "" }
            LazyColumn(Modifier.weight(1f)) {
              items(12) { i ->
                @Suppress("UNUSED_VARIABLE") val r = tick
                val name = if (FREQS[i] < 1000) tr(R.string.hz, FREQS[i]) else tr(R.string.khz, FREQS[i]/1000)
                val v = d.gains[i]
                Text(tr(R.string.db_line, name, v.roundToInt()), Modifier.clearAndSetSemantics {})
                Slide(name, tr(R.string.decibels, v.roundToInt()), v, -12f..12f, done = { keep(i) }) { live(i, it.roundToInt().toFloat()) }
              }
            }
            Row {
              Btn(if (d.eqOn) tr(R.string.eq_on) else tr(R.string.eq_off), Modifier.weight(1f)) { d.eqOn = !d.eqOn; Audio.prefs.edit().putBoolean("eqOn", d.eqOn).apply(); tick++; say(if (d.eqOn) tr(R.string.eq_on) else tr(R.string.eq_off)) }
              Btn(tr(R.string.reset), Modifier.weight(1f)) { repeat(12) { set(it, 0f) }; say(tr(R.string.eq_reset)) }
            }
          }
          "ps" -> Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            fun set(speed: Float, pitch: Float) { Audio.setSpeedPitch(speed, pitch); tick++ }
            var tuning by remember { mutableStateOf(Audio.prefs.getBoolean("tuningMode", false)) }
            for (isPitch in listOf(false, true)) key(isPitch) { Column(Modifier.weight(if (isPitch) 1.5f else 1f)) {
              val pp = PlaybackParameters(Audio.speed, Audio.pitch); val name = if (isPitch) tr(R.string.pitch) else tr(R.string.speed)
              // Percent with two decimals, so that quarter steps survive.
              val pct = ((if (isPitch) pp.pitch else pp.speed) * 10000).roundToInt() / 100f
              var drag by remember { mutableStateOf<Float?>(null) }
              val value = drag ?: pct
              val x = drag?.roundToInt()?.toFloat() ?: pct // the slider itself moves in whole percents
              val shown = if (!isPitch) "${decimal(x)}%" else (if (x > 100) "+" else "") + "${decimal(x - 100)}%"
              fun spoken(v: Float) = if (!isPitch) decimal(v) else if (v > 100) tr(R.string.plus_n, decimal(v - 100)) else if (v < 100) tr(R.string.minus_n, decimal(100 - v)) else decimal(0f)
              fun put(x: Float) { val f = x.coerceIn(50f, 150f) / 100f; if (isPitch) set(pp.speed, f) else set(f, pp.pitch) }
              // Tuning mode moves by quarters. Normal mode moves by ones and lands on whole numbers.
              val fine = isPitch && tuning
              val size = if (fine) 0.25f else 1f
              fun step(direction: Int) {
                val next = ((if (fine) pct else pct.roundToInt().toFloat()) + direction * size).coerceIn(50f, 150f)
                put(next); say(tr(R.string.name_percent, name, spoken(next)))
              }
              Text("$name: $shown", Modifier.semantics { contentDescription = tr(R.string.name_percent, name, spoken(x)) })
              Btn(if (fine) tr(R.string.minus_fine, name, decimal(size)) else tr(R.string.minus_one, name), shown = "-${decimal(size)}%") { step(-1) }
              Slide(name, tr(R.string.percent_of, spoken(x)), value, 50f..150f, done = { drag?.let { put(it.roundToInt().toFloat()) }; drag = null }) { drag = it }
              Btn(if (fine) tr(R.string.plus_fine, name, decimal(size)) else tr(R.string.plus_one, name), shown = "+${decimal(size)}%") { step(1) }
              if (!isPitch) Btn(tr(R.string.reset_speed), shown = tr(R.string.reset)) { put(100f); say(tr(R.string.was_reset, name)) }
              else Row(Modifier.fillMaxWidth()) {
                Btn(tr(if (tuning) R.string.tuning_on else R.string.tuning_off), Modifier.weight(1f), pad = 2.dp,
                  shown = tr(R.string.tune_short) + if (tuning) "*" else "") {
                  tuning = !tuning
                  Audio.prefs.edit().putBoolean("tuningMode", tuning).apply()
                  say(tr(if (tuning) R.string.tuning_on else R.string.tuning_off))
                }
                Btn(tr(if (Audio.preserveFormants) R.string.speech_on else R.string.speech_off), Modifier.weight(1f), pad = 2.dp,
                  shown = tr(R.string.speech_short) + if (Audio.preserveFormants) "*" else "") {
                  val on = !Audio.preserveFormants
                  Audio.useFormants(on)
                  say(tr(if (on) R.string.speech_on else R.string.speech_off))
                }
                Btn(tr(R.string.reset_pitch), Modifier.weight(1f), pad = 2.dp, shown = tr(R.string.reset)) { put(100f); say(tr(R.string.was_reset, name)) }
              }
            } }
            }
          }
          else -> {
            val d = Audio.dsp; var open by remember { mutableStateOf(false) }
            val presets = listOf(tr(R.string.norm_off) to null, tr(R.string.norm_loud) to -14f, tr(R.string.norm_standard) to -16f, tr(R.string.norm_music) to -18f, tr(R.string.norm_broadcast) to -23f)
            Text(tr(R.string.normalizer_heading), Modifier.semantics { heading() })
            Btn(tr(R.string.normalize_label, presets.firstOrNull { it.second == d.target }?.first ?: tr(R.string.norm_off)), shown = tr(R.string.normalize_short, d.target?.let { "${it.toInt()} LUFS" } ?: tr(R.string.off))) { open = true }
            DropdownMenu(open, { open = false }) {
              presets.forEach { (label, v) -> DropdownMenuItem({ Text(label) }, { d.target = v; Audio.prefs.edit().putFloat("target", v ?: 0f).apply(); open = false; tick++; say(label) }, Modifier.asButton(label) { d.target = v; Audio.prefs.edit().putFloat("target", v ?: 0f).apply(); open = false; tick++; say(label) }) }
            }
            Btn(tr(R.string.smooth_label, if (d.smooth) tr(R.string.on) else tr(R.string.off)), shown = tr(R.string.smooth_short, if (d.smooth) tr(R.string.on) else tr(R.string.off))) { d.smooth = !d.smooth; Audio.prefs.edit().putBoolean("smooth", d.smooth).apply(); tick++; say(if (d.smooth) tr(R.string.on) else tr(R.string.off)) }
          }
        }
      }
      if (dialog == "choose" || dialog == "add") PlaylistDialog(dialog == "add", ::say) { dialog = "" }
      if (screen in listOf("main", "eq", "ps", "fx", "balance")) {
        @Suppress("UNUSED_VARIABLE") val refresh = tick
        val p = Audio.player
        Transport(moved, isPlayingNow(),
          when (p.repeatMode) { Player.REPEAT_MODE_ALL -> 1; Player.REPEAT_MODE_ONE -> 2; else -> 0 },
          p.shuffleModeEnabled,
          screen == "main", ::say)
      }
    }
  }

  private fun isPlayingNow() = Audio.player.let { Audio.gap || it.isPlaying || (it.playWhenReady && it.playbackState == Player.STATE_BUFFERING) }

  // Changing values are parameters, so Compose recomposes this when they change.
  @Composable fun Transport(moved: Int, playing: Boolean, mode: Int, shuffle: Boolean, full: Boolean, say: (String) -> Unit) {
    val p = Audio.player
    var drag by remember { mutableStateOf<Float?>(null) }
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(0L) }
    LaunchedEffect(full, playing, moved) {
      pos = p.currentPosition; dur = p.duration.coerceAtLeast(0L)
      while (full && playing) { delay(500); pos = p.currentPosition; dur = p.duration.coerceAtLeast(0L) }
    }
    fun jump(ms: Long) = p.seekTo((p.currentPosition + ms).coerceIn(0, p.duration.coerceAtLeast(0)))
    if (full) {
    Text(tr(R.string.current_time, time(pos)), Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp).semantics { contentDescription = tr(R.string.current_spoken, time(pos)) }, maxLines = 1)
    Text(tr(R.string.remaining_time, time(dur - pos)), Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp).semantics { contentDescription = tr(R.string.remaining_spoken, time(dur - pos)) }, maxLines = 1)
    Spacer(Modifier.height(8.dp))
    // Media controls stay left to right in every language.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
    // Side buttons get the same width as Previous and Next below them.
    val middle = if (Audio.prefs.getBoolean("three", false)) 1f else 3f
    Row {
      Btn(if (shuffle) tr(R.string.shuffle_on_label) else tr(R.string.shuffle_off_label), Modifier.weight(1f), shown = if (shuffle) tr(R.string.shuf_on) else tr(R.string.shuf)) {
        val on = !p.shuffleModeEnabled
        p.shuffleModeEnabled = on
        say(if (on) tr(R.string.shuffle_on) else tr(R.string.shuffle_off))
      }
      val frac = drag ?: if (dur > 0) pos.toFloat() / dur else 0f
      Box(Modifier.weight(middle)) {
        Slider(frac, { drag = it }, Modifier.semantics { contentDescription = tr(R.string.position); stateDescription = tr(R.string.played, (frac*100).roundToInt()) },
          onValueChangeFinished = { drag?.let { if (dur > 0) { pos = (it * dur).toLong(); p.seekTo(pos) } }; drag = null })
      }
      val modes = listOf(tr(R.string.repeat_none), tr(R.string.repeat_all), tr(R.string.repeat_one))
      Btn(modes[mode], Modifier.weight(1f), shown = listOf(tr(R.string.all_short), tr(R.string.rep_short), tr(R.string.one_short))[mode]) {
        val m = (mode + 1) % 3
        p.repeatMode = when (m) { 0 -> Player.REPEAT_MODE_OFF; 2 -> Player.REPEAT_MODE_ONE; else -> Player.REPEAT_MODE_ALL }
        say(modes[m])
      }
    }
    }
    }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
    Row {
      val w = Modifier.weight(1f)
      val step = Audio.prefs.getInt("step", 10) * 1000L
      val three = Audio.prefs.getBoolean("three", false)
      Btn(tr(R.string.previous), w, hold = if (three) ({ jump(-2000) }) else null, shown = "⏮") { p.seekToPrevious() }
      if (!three) Btn(tr(R.string.rewind), w, hold = { jump(-2000) }, shown = "⏪") { jump(-step) }
      Btn(if (playing) tr(R.string.pause) else tr(R.string.play), w, shown = if (playing) "⏸" else "▶") {
        // Ask the player at press time, never a value from an earlier composition.
        if (isPlayingNow()) { Audio.cancelGap(); Audio.announcePlay = false; p.pause(); say(tr(R.string.paused)) } else {
          if (p.playbackState == Player.STATE_IDLE) p.prepare()
          if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
          Audio.announcePlay = true; p.playWhenReady = true; p.play()
        }
      }
      if (!three) Btn(tr(R.string.forward), w, hold = { jump(2000) }, shown = "⏩") { jump(step) }
      Btn(tr(R.string.next), w, hold = if (three) ({ jump(2000) }) else null, shown = "⏭") { Audio.next() }
    }
    }
  }
}

/** Only this scope recomposes for a message. When empty, the node has nothing to focus. */
@Composable fun StatusLine(message: () -> String, clear: () -> Unit) {
  val text = message()
  LaunchedEffect(text) { if (text.isNotEmpty()) { delay(3000); clear() } }
  Box(Modifier.size(1.dp).semantics { liveRegion = LiveRegionMode.Polite; if (text.isNotEmpty()) contentDescription = text })
}

/** One persistent node for every button, so TalkBack focus stays put. */
@Composable fun Btn(label: String, modifier: Modifier = Modifier, hold: (() -> Unit)? = null, shown: String = label, once: Boolean = false, pad: androidx.compose.ui.unit.Dp = 8.dp, onClick: () -> Unit) {
  val source = remember { MutableInteractionSource() }
  val pressed by source.collectIsPressedAsState()
  var holding by remember { mutableStateOf(false) }
  val repeatAction by rememberUpdatedState(hold)
  LaunchedEffect(holding, pressed) {
    if (!pressed) holding = false
    else if (holding && !once) while (true) { delay(300); repeatAction?.invoke() }
  }
  val colors = MaterialTheme.colorScheme
  val click = if (hold == null) Modifier.clickable(source, LocalIndication.current, role = Role.Button, onClick = onClick)
    else Modifier.combinedClickable(source, LocalIndication.current, role = Role.Button,
      onLongClick = { repeatAction?.invoke(); holding = true }, onClick = onClick)
  Box(modifier.padding(2.dp).clip(MaterialTheme.shapes.medium).background(colors.primaryContainer).heightIn(min = 56.dp)
    .asButton(label, hold, onClick).then(click).padding(horizontal = pad, vertical = 8.dp), Alignment.Center) {
    Text(shown, color = colors.onPrimaryContainer, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
  }
}

/** A single leaf accessibility node: Compose only reports the Button class for a node without semantic children. */
fun Modifier.asButton(label: String, hold: (() -> Unit)? = null, press: () -> Unit) = clearAndSetSemantics {
  contentDescription = label; role = Role.Button
  onClick(label = null) { press(); true }
  if (hold != null) onLongClick(label = null) { hold(); true }
}

@Composable fun Slide(label: String, state: String, v: Float, range: ClosedFloatingPointRange<Float>, done: (() -> Unit)? = null, steps: Int = 0, set: (Float) -> Unit) =
  Slider(v, set, Modifier.semantics { contentDescription = label; stateDescription = state }, valueRange = range, steps = steps, onValueChangeFinished = done)

/** Up to two decimals, in the digits of the phone language. */
fun decimal(v: Float): String = java.text.DecimalFormat("0.##").format(v.toDouble())

fun time(ms: Long): String { val s = ms.coerceAtLeast(0) / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60) }
