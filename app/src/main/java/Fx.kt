package com.example.player
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioDeviceCallback
import android.os.Build
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.*
import kotlin.math.roundToInt

/** Schroeder reverb for one channel: four damped combs and two all-pass filters. */
class Reverb(fs: Int, spread: Int) {
  private val combs = intArrayOf(1116, 1277, 1422, 1557).map { DoubleArray(((it + spread) * fs / 44100).coerceAtLeast(1)) }
  private val passes = intArrayOf(556, 341).map { DoubleArray(((it + spread) * fs / 44100).coerceAtLeast(1)) }
  private val pos = IntArray(6); private val low = DoubleArray(4)
  fun reset() { combs.forEach { it.fill(0.0) }; passes.forEach { it.fill(0.0) }; pos.fill(0); low.fill(0.0) }
  fun run(x: Double, feedback: Double): Double {
    var out = 0.0
    for (i in 0..3) { val b = combs[i]; val y = b[pos[i]]; low[i] = y * 0.7 + low[i] * 0.3; b[pos[i]] = x + low[i] * feedback.coerceAtMost(0.92); pos[i] = (pos[i] + 1) % b.size; out += y }
    out *= 0.25
    for (i in 0..1) { val b = passes[i]; val j = i + 4; val d = b[pos[j]]; b[pos[j]] = out + d * 0.5; out = d - out; pos[j] = (pos[j] + 1) % b.size }
    return out
  }
}

fun loadFx() = with(Audio.dsp) {
  val p = Audio.prefs
  fxOn = p.getBoolean("fxOn", false); mix = p.getFloat("mix", 0f); room = p.getFloat("room", 0.5f)
  bass = p.getFloat("bass", 0f); width = p.getFloat("width", 0f)
  balance = p.getFloat("balance", 50f)
}

private val presets get() = listOf(tr(R.string.none) to (0f to 0.5f), tr(R.string.small_room) to (0.2f to 0.2f), tr(R.string.medium_room) to (0.3f to 0.45f),
  tr(R.string.large_hall) to (0.4f to 0.75f), tr(R.string.concert_hall) to (0.45f to 0.9f), tr(R.string.plate) to (0.5f to 0.6f))

@Composable fun ColumnScope.SoundEffect(say: (String) -> Unit) {
  val d = Audio.dsp
  var on by remember { mutableStateOf(d.fxOn) }
  val v = remember { mutableStateListOf(d.mix, d.room, d.bass, d.width) }
  var open by remember { mutableStateOf(false) }
  fun apply() { d.fxOn = on; d.mix = v[0]; d.room = v[1]; d.bass = v[2]; d.width = v[3] }
  fun save() { apply(); Audio.prefs.edit().putBoolean("fxOn", on).putFloat("mix", v[0]).putFloat("room", v[1]).putFloat("bass", v[2]).putFloat("width", v[3]).apply() }
  Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
    listOf(tr(R.string.reverb_mix), tr(R.string.room_size), tr(R.string.bass_boost), tr(R.string.stereo_width)).forEachIndexed { i, name ->
      val text = tr(R.string.percent_n, (v[i] * 100).roundToInt())
      Text(tr(R.string.effect_value, name, text), Modifier.clearAndSetSemantics {})
      Slide(name, text, v[i], 0f..1f, done = ::save) { v[i] = it; apply() }
    }
  }
  Row {
    Btn(if (on) tr(R.string.effects_on) else tr(R.string.effects_off), Modifier.weight(1f)) { on = !on; save(); say(if (on) tr(R.string.effects_on) else tr(R.string.effects_off)) }
    Box(Modifier.weight(1f)) {
      Btn(tr(R.string.reverb_preset), shown = tr(R.string.preset_short)) { open = true }
      DropdownMenu(open, { open = false }) {
        presets.forEach { (n, p) ->
          val pick = { v[0] = p.first; v[1] = p.second; save(); open = false; say(n) }
          DropdownMenuItem({ Text(n) }, pick, Modifier.asButton(n, press = pick))
        }
      }
    }
    Btn(tr(R.string.reset), Modifier.weight(1f)) { v[0] = 0f; v[1] = 0.5f; v[2] = 0f; v[3] = 0f; save(); say(tr(R.string.effects_reset)) }
  }
}

/** A vertical radio list. Every row is a persistent node. */
@Composable private fun Options(title: String, names: List<String>, chosen: Int, pick: (Int) -> Unit) {
  Text(title, Modifier.semantics { heading() })
  names.forEachIndexed { i, name ->
    Btn(if (i == chosen) tr(R.string.item_selected, name) else name, Modifier.fillMaxWidth()) { pick(i) }
  }
}

@Composable fun SeekStepSettings(say: (String) -> Unit) {
  val steps = listOf(5, 10, 15, 20, 30, 60)
  var step by remember { mutableIntStateOf(Audio.prefs.getInt("step", 10)) }
  Column(Modifier.verticalScroll(rememberScrollState())) {
    Options(tr(R.string.seek_step), steps.map { tr(R.string.seconds_n, it) }, steps.indexOf(step)) {
      step = steps[it]; Audio.prefs.edit().putInt("step", step).apply(); say(tr(R.string.seconds_selected, step))
    }
  }
}

@Composable fun PlaybackButtonSettings(say: (String) -> Unit) {
  var three by remember { mutableStateOf(Audio.prefs.getBoolean("three", false)) }
  Column(Modifier.verticalScroll(rememberScrollState())) {
    Options(tr(R.string.buttons_title), listOf(tr(R.string.three_buttons), tr(R.string.five_buttons)), if (three) 0 else 1) {
      three = it == 0; Audio.prefs.edit().putBoolean("three", three).apply(); say(tr(R.string.buttons_selected, if (three) 3 else 5))
    }
  }
}

val TRANSITIONS: List<String> get() = listOf(tr(R.string.gap_mode), tr(R.string.gapless), tr(R.string.fade_mode))

@Composable fun TransitionSettings(say: (String) -> Unit) {
  var mode by remember { mutableIntStateOf(Audio.prefs.getInt("mode", 1)) }
  var fade by remember { mutableIntStateOf(Audio.prefs.getInt("fade", 3)) }
  Column(Modifier.verticalScroll(rememberScrollState())) {
    Options(tr(R.string.track_transition), TRANSITIONS, mode) {
      mode = it; Audio.prefs.edit().putInt("mode", it).apply(); Audio.applyTransition(); Audio.applyVolume(); say(tr(R.string.selected_say, TRANSITIONS[it]))
    }
    if (mode == 2) {
      Text(tr(R.string.fade_value, fade), Modifier.clearAndSetSemantics {})
      fun set(v: Int) { fade = v.coerceIn(1, 10); Audio.prefs.edit().putInt("fade", fade).apply(); Audio.applyVolume() }
      Slide(tr(R.string.fade_duration), tr(R.string.seconds_n, fade), fade.toFloat(), 1f..10f, steps = 8) { set(it.roundToInt()) }
      Row {
        Btn(tr(R.string.fade_minus), Modifier.weight(1f), shown = tr(R.string.minus1s)) { set(fade - 1); say(tr(R.string.seconds_n, fade)) }
        Btn(tr(R.string.fade_plus), Modifier.weight(1f), shown = tr(R.string.plus1s)) { set(fade + 1); say(tr(R.string.seconds_n, fade)) }
      }
    }
  }
}

@Composable fun AudioBalance(say: (String) -> Unit) {
  var balance by remember { mutableFloatStateOf(Audio.dsp.balance) }
  fun put(v: Float) { balance = v; Audio.dsp.balance = v }
  fun save() { Audio.prefs.edit().putFloat("balance", balance).apply() }
  val n = balance.roundToInt()
  val side = if (n < 50) tr(R.string.left_side) else if (n > 50) tr(R.string.right_side) else tr(R.string.center)
  Column(Modifier.verticalScroll(rememberScrollState())) {
    Text(tr(R.string.balance), Modifier.semantics { heading() })
    Text(tr(R.string.balance_line, n, side))
    // Left stays on the left in right-to-left languages too.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
      Slide(tr(R.string.balance), tr(R.string.balance_state, n, side), balance, 0f..100f, done = ::save) { put(it.roundToInt().toFloat()) }
    }
    Btn(tr(R.string.reset_balance), Modifier.fillMaxWidth()) { put(50f); save(); say(tr(R.string.balance_reset)) }
  }
}

@Composable fun HeadphoneSettings(say: (String) -> Unit) {
  Column(Modifier.verticalScroll(rememberScrollState())) {
    var head by remember { mutableStateOf(Audio.prefs.getBoolean("head", false)) }
    Btn(tr(R.string.headset_compat, if (head) tr(R.string.on) else tr(R.string.off)), Modifier.fillMaxWidth()) { head = !head; Audio.prefs.edit().putBoolean("head", head).apply(); say(if (head) tr(R.string.on) else tr(R.string.off)) }
    val presses = remember { mutableStateListOf(*Array(3) { Audio.prefs.getInt("press${it + 1}", it) }) }
    val actions = listOf(tr(R.string.play_or_pause), tr(R.string.next), tr(R.string.previous))
    for (i in 1..3) {
      val now = presses[i - 1]
      Btn(tr(R.string.press_action, i, actions[now]), Modifier.fillMaxWidth()) {
        val next = (now + 1) % 3; Audio.prefs.edit().putInt("press$i", next).apply(); presses[i - 1] = next; say(actions[next])
      }
    }
  }
}

private fun outputs(c: Context) = c.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
private fun label(d: AudioDeviceInfo) = when (d.type) {
  AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> tr(R.string.speaker)
  AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> tr(R.string.bluetooth, d.productName)
  AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> tr(R.string.wired)
  AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> tr(R.string.usb, d.productName)
  else -> null
}

@Composable fun DeviceSettings(say: (String) -> Unit) {
  val c = LocalContext.current
  var chosen by remember { mutableStateOf(Audio.prefs.getString("device", "default")!!) }
  var devices by remember { mutableStateOf(outputs(c).toList()) }
  DisposableEffect(Unit) {
    val am = c.getSystemService(AudioManager::class.java)
    val watch = object : AudioDeviceCallback() {
      override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) { devices = outputs(c).toList(); loadDevice(c) }
      override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { devices = outputs(c).toList()
        val saved = Audio.prefs.getString("device", null)
        if (saved != null && saved != "default" && devices.none { deviceKey(it) == saved }) {
          Audio.playerOrNull()?.setPreferredAudioDevice(null)
        }
      }
    }
    am.registerAudioDeviceCallback(watch, null)
    onDispose { am.unregisterAudioDeviceCallback(watch) }
  }
  val list = listOf(Triple("default", tr(R.string.system_default), null as AudioDeviceInfo?)) + devices.mapNotNull { d -> label(d)?.let { Triple(deviceKey(d), it, d) } }
  Column(Modifier.verticalScroll(rememberScrollState())) {
    val missing = list.none { it.first == chosen }
    if (missing) Text(tr(R.string.disconnected))
    list.forEach { (id, n, d) ->
      Btn(if (id == chosen || (missing && id == "default")) tr(R.string.item_selected, n) else n, Modifier.fillMaxWidth()) {
        chosen = id; Audio.prefs.edit().putString("device", id).apply(); Audio.player.setPreferredAudioDevice(d); say(tr(R.string.selected_say, n))
      }
    }
  }
}
private fun deviceKey(d: AudioDeviceInfo) = "${d.type}|${d.productName}|${if (Build.VERSION.SDK_INT >= 28) d.address else ""}"
fun loadDevice(c: Context, player: androidx.media3.exoplayer.ExoPlayer? = Audio.playerOrNull()) {
  val n = Audio.prefs.getString("device", null) ?: return
  outputs(c).firstOrNull { deviceKey(it) == n }?.let { player?.setPreferredAudioDevice(it) }
}

@Composable fun TtsSettings(say: (String) -> Unit) {
  val c = LocalContext.current
  var engine by remember { mutableStateOf(Audio.prefs.getString("tts", null)) }
  var rate by remember { mutableFloatStateOf(Audio.prefs.getFloat("rate", 1f)) }
  var engines by remember { mutableStateOf(emptyList<TextToSpeech.EngineInfo>()) }
  var ready by remember { mutableStateOf(false) }
  val disposed = remember(engine) { booleanArrayOf(false) }
  val tts = remember(engine) {
    ready = false
    lateinit var t: TextToSpeech
    t = TextToSpeech(c.applicationContext, { status ->
      Handler(Looper.getMainLooper()).post {
        if (!disposed[0] && status == TextToSpeech.SUCCESS) { ready = true; engines = t.engines }
      }
    }, engine)
    t
  }
  DisposableEffect(tts) { onDispose { disposed[0] = true; tts.shutdown() } }
  LaunchedEffect(tts) { engines = runCatching { tts.engines }.getOrDefault(engines) }
  Column(Modifier.verticalScroll(rememberScrollState())) {
    engines.forEach { e ->
      Btn(if (e.name == engine) tr(R.string.item_selected, e.label) else e.label, Modifier.fillMaxWidth()) {
        engine = e.name; Audio.prefs.edit().putString("tts", e.name).apply(); say(tr(R.string.selected_say, e.label))
      }
    }
    Text(tr(R.string.speech_rate_value, (rate * 100).roundToInt()), Modifier.clearAndSetSemantics {})
    Slide(tr(R.string.speech_rate), tr(R.string.percent_n, (rate * 100).roundToInt()), rate, 0.5f..2f) { rate = it; Audio.prefs.edit().putFloat("rate", it).apply() }
    Btn(tr(R.string.preview), Modifier.fillMaxWidth()) { if (!ready) say(tr(R.string.not_ready)) else { tts.setSpeechRate(rate); tts.speak(tr(R.string.preview_text), TextToSpeech.QUEUE_FLUSH, null, "preview") } }
  }
}
