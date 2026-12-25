package com.example.player
import android.content.*
import android.content.pm.PackageManager
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.os.*
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.IntentCompat
import kotlinx.coroutines.*
import org.json.JSONArray
import java.io.File
import android.view.KeyEvent
import androidx.media3.common.*
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.*
import androidx.media3.exoplayer.audio.*
import androidx.media3.session.*
import java.nio.ByteBuffer
import kotlin.math.*

val FREQS = intArrayOf(32,64,125,250,500,1000,2000,4000,8000,12000,16000,20000)

class Biquad(private val b0: Double, private val b1: Double, private val b2: Double, private val a1: Double, private val a2: Double) {
  private var z1 = 0.0; private var z2 = 0.0
  fun reset() { z1 = 0.0; z2 = 0.0 }
  fun run(x: Double): Double { val y = b0*x + z1; z1 = b1*x - a1*y + z2; z2 = b2*x - a2*y; return y }
  companion object {
    fun make(type: Int, f: Double, fs: Double, db: Double, q: Double): Biquad {
      if (fs <= 0.0 || q <= 0.0 || f <= 0.0 || f >= fs * 0.45) return Biquad(1.0, 0.0, 0.0, 0.0, 0.0)
      val w = 2*PI*f/fs; val c = cos(w); val al = sin(w)/(2*q); val a = 10.0.pow(db/40)
      fun n(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) = Biquad(b0/a0,b1/a0,b2/a0,a1/a0,a2/a0)
      return when (type) {
        0 -> n(1+al*a, -2*c, 1-al*a, 1+al/a, -2*c, 1-al/a) // peaking
        1 -> { val s = 2*sqrt(a)*al // high shelf
          n(a*((a+1)+(a-1)*c+s), -2*a*((a-1)+(a+1)*c), a*((a+1)+(a-1)*c-s), (a+1)-(a-1)*c+s, 2*((a-1)-(a+1)*c), (a+1)-(a-1)*c-s) }
        3 -> { val s = 2*sqrt(a)*al // low shelf
          n(a*((a+1)-(a-1)*c+s), 2*a*((a-1)-(a+1)*c), a*((a+1)-(a-1)*c-s), (a+1)+(a-1)*c+s, -2*((a-1)+(a+1)*c), (a+1)+(a-1)*c-s) }
        else -> n((1+c)/2, -(1+c), (1+c)/2, 1+al, -2*c, 1-al) // high pass
      }
    }
  }
}

/** 12-band EQ, loudness normalizer, gentle compressor and peak limiter. 16-bit PCM. */
class Dsp : BaseAudioProcessor() {
  @Volatile var eqOn = false
  @Volatile var gains = FloatArray(12)
  @Volatile var target: Float? = null
  @Volatile var smooth = false
  private var used: FloatArray? = null
  private var frame = DoubleArray(0)
  @Volatile var fxOn = false
  @Volatile var mix = 0f
  @Volatile var room = 0.5f
  @Volatile var bass = 0f
  @Volatile var width = 0f

  /** Trim the quiet intro of each track (Gapless). Off for the crossfade player. */
  @Volatile var skipLeadingSilence = false
  /** False after a seek into the middle of a track, where nothing must be trimmed. */
  @Volatile var fromStart = true
  private var trimming = false
  private var trimmed = 0L
  /** Frames removed since the last flush. The audio sink adds them to the playback position. */
  @Volatile var dropped = 0L
    private set
  /** A new track follows in the same stream, without a flush. */
  fun newTrack() { fromStart = true; trimming = skipLeadingSilence; trimmed = 0 }
  /** 0 is full left, 50 centre, 100 full right. Stereo only. */
  @Volatile var balance = 50f
  private var verbs = emptyList<Reverb>()
  private var shelf = emptyList<Biquad>()
  private var shelfFor = -1f
  private var eq = emptyList<List<Biquad>>()
  private var k = emptyList<List<Biquad>>()
  private var power = 0.0; private var gain = 1.0; private var lim = 1.0; private var env = 0.0; private var peak = 0.0; private var count = 0L
  override fun onConfigure(f: AudioFormat) = if (f.encoding == C.ENCODING_PCM_16BIT && f.sampleRate > 0 && f.channelCount > 0) f else AudioFormat.NOT_SET
  private var builtRate = 0
  private var builtChannels = 0
  /** Same format: clear filter memory and keep the objects. New format: rebuild in queueInput. */
  override fun onFlush() {
    power = 0.0; gain = 1.0; lim = 1.0; env = 0.0; peak = 0.0; count = 0
    trimming = skipLeadingSilence; trimmed = 0; dropped = 0
    val rate = inputAudioFormat.sampleRate; val channels = inputAudioFormat.channelCount
    if (rate != builtRate || channels != builtChannels) {
      builtRate = rate; builtChannels = channels
      used = null; shelfFor = -1f; eq = emptyList(); shelf = emptyList(); k = emptyList(); verbs = emptyList()
    } else {
      eq.forEach { list -> list.forEach { it.reset() } }
      k.forEach { list -> list.forEach { it.reset() } }
      shelf.forEach { it.reset() }
      verbs.forEach { it.reset() }
    }
  }
  private fun coef(ms: Double) = 1 - exp(-1000.0 / (ms * inputAudioFormat.sampleRate))
  override fun queueInput(input: ByteBuffer) {
    if (!input.hasRemaining()) return
    val n = inputAudioFormat.channelCount; val fs = inputAudioFormat.sampleRate.toDouble()
    if (n <= 0 || fs <= 0) { replaceOutputBuffer(input.remaining()).put(input).flip(); return }
    val frameBytes = 2 * n
    val fullBytes = (input.remaining() / frameBytes) * frameBytes
    val out = replaceOutputBuffer(fullBytes)
    val g = gains
    if (used !== g || eq.size != n) { used = g; eq = List(n) { FREQS.indices.filter { FREQS[it] < fs*0.45 }.map { i -> Biquad.make(0, FREQS[i].toDouble(), fs, g[i].toDouble(), 1.4) } } }
    val t = target; val slow = coef(3000.0); val att = coef(10.0); val rel = coef(200.0); val limRel = coef(100.0)
    if (frame.size != n) frame = DoubleArray(n)
    val useEq = eqOn; val useFx = fxOn; val wet = mix; val size = room; val wide = width; val squash = smooth
    val b = bass
    if (b != shelfFor || shelf.size != n) { shelfFor = b; shelf = List(n) { Biquad.make(3, 150.0, fs, b * 9.0, 0.707) } }
    if (k.size != n) k = List(n) { listOf(Biquad.make(1,1682.0,fs,3.999,0.7072), Biquad.make(2,38.1,fs,0.0,0.5)) }
    if (verbs.size != n) verbs = List(n) { Reverb(fs.toInt(), it * 23) }
    val gainRate = coef(400.0)
    while (input.remaining() >= frameBytes) {
      if (trimming) {
        val at = input.position()
        // 184 of 32768 is about -45 dBFS. Gives up after 10 seconds.
        val quiet = (0 until n).all { abs(input.getShort(at + 2 * it).toInt()) < 184 }
        if (quiet && skipLeadingSilence && fromStart && trimmed < inputAudioFormat.sampleRate * 10L) {
          input.position(at + frameBytes); trimmed++; dropped++
          continue
        }
        trimming = false
      }
      var sq = 0.0; var top = 0.0
      for (c in 0 until n) {
        var x = input.short / 32768.0
        if (useEq) for (f in eq[c]) x = f.run(x)
        if (useFx) {
          x = shelf[c].run(x)
          if (wet > 0f) x = x * (1 - 0.5 * wet) + verbs[c].run(x, 0.7 + 0.28 * size) * wet
        }
        frame[c] = x
      }
      if (useFx && n == 2) {
        val mid = (frame[0] + frame[1]) / 2; val side = (frame[0] - frame[1]) / 2 * (1 + wide)
        frame[0] = mid + side; frame[1] = mid - side
      }
      for (c in 0 until n) {
        val x = frame[c]; var w = x; for (f in k[c]) w = f.run(w)
        sq += w*w; top = max(top, abs(x))
      }
      var total = 1.0
      if (t != null) {
        val meanSq = sq / n
        if (meanSq > 1e-7) { count++; power += max(slow, 1.0 / count) * (meanSq - power) }
        peak = max(top, peak * 0.99999)
        if (power > 1e-7) {
          var db = (t - (-0.691 + 10*log10(power))).coerceIn(-24.0, 12.0)
          if (peak > 0) db = min(db, -1.0 + 6.0 - 20*log10(peak)) // at most 6 dB of limiting
          gain += gainRate * (10.0.pow(db/20) - gain)
        }
        total = gain
      }
      // After the loudness measurement, so the normalizer does not undo the balance.
      val bal = balance
      if (n == 2 && bal != 50f) {
        val norm = bal / 100.0
        frame[0] *= ((1.0 - norm) * 2.0).coerceIn(0.0, 1.0); frame[1] *= (norm * 2.0).coerceIn(0.0, 1.0)
        top = max(abs(frame[0]), abs(frame[1]))
      }
      if (squash) {
        val level = top * total
        env += (if (level > env) att else rel) * (level - env)
        if (env > 0.125) total *= (env / 0.125).pow(1.0/3 - 1)
      }
      val p = top * total; val need = if (p > 0.891) 0.891 / p else 1.0
      lim = if (need < lim) need else lim + limRel * (need - lim)
      for (x in frame) out.putShort((x * total * lim * 32768.0).coerceIn(-32768.0, 32767.0).roundToInt().toShort())
    }
    input.position(input.limit()) // drop a partial frame: never output it, never leave it queued
    out.flip()
  }
}

/** A localized string; usable inside and outside composables. */
fun tr(id: Int, vararg args: Any): String = Audio.text(id, args)

object Audio {
  fun text(id: Int, args: Array<out Any>): String = app!!.let { if (args.isEmpty()) it.getString(id) else it.getString(id, *args) }
  val dsp = Dsp()
  val rubberBandProcessor = RubberBandAudioProcessor()
  var speed by mutableStateOf(1f)
    private set
  var pitch by mutableStateOf(1f)
    private set
  var preserveFormants by mutableStateOf(false)
    private set
  fun useFormants(on: Boolean) {
    preserveFormants = on; rubberBandProcessor.preserveFormants = on; Crossfade.setFormants(on)
    prefs.edit().putBoolean("preserveFormants", on).apply()
  }
  fun setSpeedPitch(speed: Float, pitch: Float) {
    this.speed = speed.coerceIn(0.5f, 1.5f); this.pitch = pitch.coerceIn(0.5f, 1.5f)
    rubberBandProcessor.speed = this.speed; rubberBandProcessor.pitch = this.pitch
    prefs.edit().putFloat("speed", this.speed).putFloat("pitch", this.pitch).apply()
  }
  val handler by lazy { Handler(Looper.getMainLooper()) }
  private var instance: ExoPlayer? = null
  val player: ExoPlayer get() = instance!!
  private var users = 0
  private var app: Context? = null
  private var loading: Job? = null
  private val scope = MainScope()
  var gap by mutableStateOf(false)
  private var pendingGap: Runnable? = null
  var announcePlay = false
  private var resume: Runnable? = null
  private var gapWake: PowerManager.WakeLock? = null
  fun cancelGap() {
    pendingGap?.let { handler.removeCallbacks(it) }; pendingGap = null
    resume?.let { handler.removeCallbacks(it) }; gap = false
    gapWake?.let { if (it.isHeld) it.release() }
  }
  fun playerOrNull(): ExoPlayer? = instance
  fun describe(e: PlaybackException): String {
    val trace = (e.cause?.stackTrace ?: e.stackTrace)
      .take(3)
      .joinToString(" | ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
    return "${e.errorCodeName}. ${e.message}. Cause: ${e.cause?.javaClass?.simpleName ?: "none"}, ${e.cause?.message ?: "no message"} [$trace]"
  }
  fun firstIndex(p: ExoPlayer) = if (p.currentTimeline.isEmpty) 0 else p.currentTimeline.getFirstWindowIndex(p.shuffleModeEnabled)
  /** Next track; on the last one, returns to the first if wrap around is on. */
  fun next() {
    val p = instance ?: return
    if (!p.hasNextMediaItem() && prefs.getBoolean("wrapFolder", false) && p.mediaItemCount > 0) {
      val wasPlaying = gap || p.isPlaying || (p.playWhenReady && p.playbackState != Player.STATE_IDLE)
      cancelGap()
      if (p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED) p.prepare()
      p.seekTo(firstIndex(p), 0); p.playWhenReady = wasPlaying
    } else p.seekToNext()
  }
  /** Volume factor while a call is ducking the music. */
  var duck = 1f
  private fun mode() = prefs.getInt("mode", 1)
  private fun fadeFactor(p: ExoPlayer): Float {
    if (mode() != 2) return 1f
    val dur = p.duration; val pos = p.currentPosition
    val len = prefs.getInt("fade", 3).coerceAtLeast(1) * 1000f
    val known = dur > 0 && dur != C.TIME_UNSET
    val effective = if (known) minOf(len, dur / 2f) else len
    val fadeIn = (pos / effective).coerceIn(0f, 1f)
    val fadeOut = if (known) ((dur - pos).coerceAtLeast(0L) / effective).coerceIn(0f, 1f) else 1f
    return minOf(fadeIn, fadeOut)
  }
  fun applyVolume() { instance?.let { it.volume = fadeFactor(it) * duck } }
  /** Call after the transition mode changes, and whenever the queue or track changes. */
  fun applyTransition() {
    if (mode() != 2) Crossfade.release()
    instance?.pauseAtEndOfMediaItems = mode() == 0 || Sleep.waiting
    dsp.skipLeadingSilence = mode() == 1
  }
  fun resetVolume() { duck = 1f; instance?.volume = 1f }
  fun acquire(ctx: Context) {
    users++
    if (instance != null) return
    create(ctx)
    val file = File(ctx.filesDir, "queue.json")
    loading = scope.launch {
      val uris = withContext(Dispatchers.IO) { runCatching { val j = JSONArray(file.readText()); List(j.length()) { Uri.parse(j.getString(it)) } }.getOrDefault(emptyList()) }
      if (uris.isNotEmpty()) load(uris, prefs.getInt("index", 0), false)
    }
  }
  /** Release is posted, so an Activity being recreated can acquire again first. */
  fun drop() {
    users = (users - 1).coerceAtLeast(0)
    if (users > 0) return
    handler.post {
      if (users == 0 && instance != null) {
        loading?.cancel(); cancelGap(); handler.removeCallbacksAndMessages(null)
        Crossfade.release(); instance?.release(); instance = null; resume = null
      }
    }
  }
  /** A file opened from another app: plays it within its folder when the folder can be found. */
  fun open(uri: Uri) {
    val c = app ?: return
    loading?.cancel(); cancelGap() // Also stops the saved queue from replacing this one.
    loading = scope.launch {
      val found = withContext(Dispatchers.IO) { runCatching { folderOf(c, uri) }.getOrNull() }
      if (found == null) load(listOf(uri), 0, true, save = false) // Its access permission is temporary.
      else {
        prefs.edit().putString("lastFolder", found.path).apply()
        load(found.uris, found.index, true)
      }
    }
  }
  /** Names are looked up and the queue is saved off the main thread. */
  fun load(uris: List<Uri>, index: Int, play: Boolean, save: Boolean = true) {
    val c = app ?: return
    if (uris.isEmpty()) return
    loading?.cancel(); cancelGap(); Crossfade.cancel()
    loading = scope.launch {
      val items = withContext(Dispatchers.IO) {
        ensureActive()
        val names = HashMap<String, String>()
        runCatching { c.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME), null, null, null)?.use {
          while (it.moveToNext()) names[it.getString(0)] = it.getString(1) ?: tr(R.string.track)
        } }
        ensureActive()
        if (save) runCatching { File(c.filesDir, "queue.json").writeText(JSONArray(uris.map { it.toString() }).toString()) }
        uris.map { u ->
          ensureActive()
          val name = (if (u.authority == MediaStore.AUTHORITY) names[u.lastPathSegment] else null) ?: runCatching { c.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull() ?: u.lastPathSegment?.takeIf { u.scheme == "file" }
          MediaItem.Builder().setUri(u).setMediaMetadata(MediaMetadata.Builder().setTitle(name ?: tr(R.string.track)).build()).build()
        }
      }
      val p = instance ?: return@launch
      p.setMediaItems(items, index.coerceIn(0, items.lastIndex), 0); p.prepare()
      if (play) p.play()
    }
  }
  lateinit var prefs: SharedPreferences
  var a = -1L; var b = -1L
  val attributes: AudioAttributes get() = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
  /** A player with our audio processing. Each player needs its own processors. */
  fun builder(app: Context, effects: Dsp, stretch: RubberBandAudioProcessor): ExoPlayer.Builder {
    val factory = object : DefaultRenderersFactory(app) {
      override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
        object : ForwardingAudioSink(DefaultAudioSink.Builder(context)
          .setEnableFloatOutput(false).setEnableAudioTrackPlaybackParams(false)
          // Both processors turn themselves off for anything but 16-bit PCM.
          .setAudioProcessorChain(StretchingChain(effects, stretch)).build()) {
          // The renderer calls this between two tracks of a gapless transition.
          override fun handleDiscontinuity() { effects.newTrack(); super.handleDiscontinuity() }
        }
    }
    return ExoPlayer.Builder(app, factory)
  }
  fun toast(message: String) { app?.let { android.widget.Toast.makeText(it, message, android.widget.Toast.LENGTH_SHORT).show() } }
  private fun create(ctx: Context) {
    val app = ctx.applicationContext
    this.app = app
    prefs = app.getSharedPreferences("p", 0)
    dsp.eqOn = prefs.getBoolean("eqOn", false)
    dsp.gains = FloatArray(12) { prefs.getFloat("g$it", 0f) }
    dsp.target = prefs.getFloat("target", 0f).takeIf { it != 0f }
    dsp.smooth = prefs.getBoolean("smooth", false)
    loadFx()
    val player = builder(app, dsp, rubberBandProcessor).setHandleAudioBecomingNoisy(true)
      .setAudioAttributes(attributes, true)
      .setWakeMode(C.WAKE_MODE_LOCAL).build()
    instance = player
    setSpeedPitch(prefs.getFloat("speed", 1f), prefs.getFloat("pitch", 1f))
    useFormants(prefs.getBoolean("preserveFormants", false))
    val h = handler
    val resume = Runnable { gap = false; player.play() }
    this.resume = resume
    player.repeatMode = prefs.getInt("repeat", Player.REPEAT_MODE_OFF)
    player.shuffleModeEnabled = prefs.getBoolean("shuffle", false)
    // Runs only while audio is playing: A-B loop and fade volume.
    val ticker = object : Runnable {
      override fun run() {
        if (!player.isPlaying) return
        if (a >= 0 && b >= 0 && player.currentPosition >= b) player.seekTo(a)
        val crossing = mode() == 2 && Crossfade.tick(app, player)
        val factor = fadeFactor(player)
        player.volume = factor * duck
        // Finer steps while a fade is in progress.
        val pace = if (factor < 1f || crossing) 40L else 100L
        val toB = if (b >= 0) ((b - player.currentPosition) / speed).toLong() else pace
        h.postDelayed(this, toB.coerceIn(10L, pace))
      }
    }
    applyTransition()
    // Keeps the CPU awake through the silent gap, when the player holds no wake lock.
    gapWake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "player:gap")
      .apply { setReferenceCounted(false) }
    fun startGap() { gap = true; gapWake?.acquire(3000); h.postDelayed(resume, 1500) }
    loadDevice(app)
    player.addListener(object : Player.Listener {
      override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        dsp.fromStart = newPosition.positionMs < 500
        if (reason == Player.DISCONTINUITY_REASON_SEEK && !Crossfade.switching) Crossfade.cancel()
      }
      override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
        if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) Crossfade.cancel()
      }
      override fun onMediaItemTransition(m: MediaItem?, r: Int) { if (!Crossfade.switching) Crossfade.cancel(); cancelGap(); applyTransition(); if (mode() == 2) player.volume = 0f; a = -1; b = -1; prefs.edit().putInt("index", player.currentMediaItemIndex).apply() }
      override fun onIsPlayingChanged(isPlaying: Boolean) {
        h.removeCallbacks(ticker)
        if (isPlaying) ticker.run()
        else applyVolume() // Not full volume: a buffering new track must stay silent for its fade.
      }
      override fun onRepeatModeChanged(repeatMode: Int) { prefs.edit().putInt("repeat", repeatMode).apply() }
      override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) { prefs.edit().putBoolean("shuffle", shuffleModeEnabled).apply() }
      override fun onPlaybackStateChanged(playbackState: Int) {
        // The last item of the queue ends instead of pausing.
        if (playbackState == Player.STATE_ENDED && Sleep.waiting) { player.pause(); Sleep.finish(); return }
        // playWhenReady: seeking to the end while paused must not start playback.
        if (playbackState == Player.STATE_ENDED && player.playWhenReady && !player.pauseAtEndOfMediaItems &&
          player.repeatMode == Player.REPEAT_MODE_OFF && prefs.getBoolean("wrapFolder", false) && player.mediaItemCount > 0) {
          player.seekTo(firstIndex(player), 0); player.prepare(); player.play()
        }
        // With a gap, the last track ends instead of pausing, so wrap around here.
        if (playbackState == Player.STATE_ENDED && player.playWhenReady && mode() == 0 &&
          player.repeatMode == Player.REPEAT_MODE_OFF && prefs.getBoolean("wrapFolder", false) && player.mediaItemCount > 0) {
          val wrapAround = Runnable { pendingGap = null; player.pause(); player.seekTo(firstIndex(player), 0); startGap() }
          pendingGap = wrapAround; h.post(wrapAround)
        }
      }
      override fun onPlayerError(error: PlaybackException) {
        Crossfade.cancel()
        android.widget.Toast.makeText(app, tr(R.string.playback_error, describe(error)), android.widget.Toast.LENGTH_LONG).show()
      }
      override fun onPlayWhenReadyChanged(play: Boolean, reason: Int) {
        Crossfade.cancel()
        cancelGap()
        // Any later play or pause overrides the pending resume after a call.
        Calls.forget()
        if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM || !player.pauseAtEndOfMediaItems) return
        if (Sleep.waiting) { Sleep.finish(); return }
        // Posted so the transition callback runs before the resume is scheduled, not after.
        val next = Runnable {
          pendingGap = null
          if (player.repeatMode == Player.REPEAT_MODE_ONE) player.seekTo(0)
          else if (player.hasNextMediaItem()) player.seekToNextMediaItem() else if (prefs.getBoolean("wrapFolder", false) && player.mediaItemCount > 0) player.seekTo(firstIndex(player), 0)
          else return@Runnable
          startGap()
        }
        pendingGap = next
        h.post(next)
      }
    })
  }
}

/** Phone call handling. All calls arrive on the main thread. */
object Calls {
  const val PAUSE_RESUME = 0
  const val PAUSE_ONLY = 1
  const val DUCK = 2
  const val REJECT = 3
  private var app: Context? = null
  private var listener: Any? = null
  private var last = TelephonyManager.CALL_STATE_IDLE
  private var resumeAfter = false
  private var ducked = false
  fun forget() { resumeAfter = false }

  /** Safe to call repeatedly. Does nothing until the phone permission is allowed. */
  @Suppress("DEPRECATION")
  fun register(ctx: Context) {
    if (listener != null) return
    val c = ctx.applicationContext
    if (c.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
    val phone = c.getSystemService(TelephonyManager::class.java) ?: return
    app = c
    listener = runCatching<Any> {
      if (Build.VERSION.SDK_INT >= 31) {
        val l = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
          override fun onCallStateChanged(state: Int) = changed(state)
        }
        phone.registerTelephonyCallback(c.mainExecutor, l); l
      } else {
        val l = object : PhoneStateListener() {
          override fun onCallStateChanged(state: Int, phoneNumber: String?) = changed(state)
        }
        phone.listen(l, PhoneStateListener.LISTEN_CALL_STATE); l
      }
    }.getOrNull()
  }

  @Suppress("DEPRECATION")
  fun unregister() {
    val l = listener ?: return
    val phone = app?.getSystemService(TelephonyManager::class.java)
    runCatching {
      if (Build.VERSION.SDK_INT >= 31) phone?.unregisterTelephonyCallback(l as TelephonyCallback)
      else phone?.listen(l as PhoneStateListener, PhoneStateListener.LISTEN_NONE)
    }
    listener = null; last = TelephonyManager.CALL_STATE_IDLE; resumeAfter = false; unduck()
  }

  private fun changed(state: Int) {
    val before = last; last = state
    if (state == TelephonyManager.CALL_STATE_IDLE) { if (before != state) ended(); return }
    // Only the first change of a call. A second, waiting call must never end the current one.
    if (before != TelephonyManager.CALL_STATE_IDLE) return
    val p = Audio.playerOrNull() ?: return
    val playing = Audio.gap || (p.playWhenReady && p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED)
    var action = Audio.prefs.getInt("callAction", PAUSE_RESUME)
    if (action == REJECT) {
      if (state == TelephonyManager.CALL_STATE_RINGING && playing && reject()) return
      action = PAUSE_RESUME
    }
    if (action == DUCK) {
      ducked = true; Audio.duck = 0.2f
      // Without this the player's own audio focus handling would pause it.
      p.setAudioAttributes(p.audioAttributes, false); Audio.applyVolume()
    } else if (playing) {
      Audio.cancelGap(); Audio.announcePlay = false; p.pause()
      resumeAfter = action == PAUSE_RESUME
    }
  }

  private fun ended() {
    unduck()
    if (!resumeAfter) return
    resumeAfter = false
    val p = Audio.playerOrNull() ?: return
    if (p.playbackState == Player.STATE_IDLE) p.prepare()
    p.play()
  }

  private fun unduck() {
    if (!ducked) return
    ducked = false; Audio.duck = 1f
    Audio.playerOrNull()?.let { it.setAudioAttributes(it.audioAttributes, true); Audio.applyVolume() }
  }

  @Suppress("DEPRECATION")
  private fun reject(): Boolean {
    val c = app ?: return false
    if (Build.VERSION.SDK_INT < 28 || c.checkSelfPermission(android.Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return false
    return runCatching { c.getSystemService(TelecomManager::class.java).endCall() }.getOrDefault(false)
  }
}

/** Sleep timer. Lives outside the UI and counts on Audio.handler. */
object Sleep {
  const val PAUSE = 0
  const val AFTER_TRACK = 1
  const val CLOSE = 2
  /** Selected duration in minutes; 0 is off. */
  var chosen by mutableIntStateOf(0)
    private set
  /** Whole minutes left, rounded up. */
  var left by mutableIntStateOf(0)
    private set
  /** Time is up; waiting for the current track to end. */
  var waiting by mutableStateOf(false)
    private set
  val active get() = chosen > 0
  val closers = mutableSetOf<() -> Unit>()
  var stopService: (() -> Unit)? = null
  private var end = 0L
  private val tick: Runnable = object : Runnable {
    override fun run() {
      // elapsedRealtime also counts time the phone spent asleep.
      val ms = end - SystemClock.elapsedRealtime()
      if (ms <= 0) { expire(); return }
      left = ((ms + 59_999) / 60_000).toInt()
      Audio.handler.postDelayed(this, ms.coerceAtMost(1000))
    }
  }

  fun start(minutes: Int) {
    cancel()
    chosen = minutes; end = SystemClock.elapsedRealtime() + minutes * 60_000L
    tick.run()
  }

  fun cancel() {
    Audio.handler.removeCallbacks(tick)
    chosen = 0; left = 0
    if (waiting) { waiting = false; Audio.playerOrNull()?.pauseAtEndOfMediaItems = Audio.prefs.getInt("mode", 1) == 0 }
  }

  fun finish() = cancel()

  /** A new action chosen while waiting for the track to end applies at once. */
  fun actionChanged() { if (waiting && Audio.prefs.getInt("sleepAction", PAUSE) != AFTER_TRACK) expire() }

  private fun expire() {
    val p = Audio.playerOrNull() ?: run { cancel(); return }
    val action = Audio.prefs.getInt("sleepAction", PAUSE)
    Calls.forget()
    if (action == AFTER_TRACK && p.isPlaying) {
      waiting = true; left = 0; p.pauseAtEndOfMediaItems = true
      return
    }
    cancel(); Audio.cancelGap(); Audio.announcePlay = false; p.pause()
    if (action == CLOSE) { p.stop(); closers.toList().forEach { it() }; stopService?.invoke() }
  }
}

class PlayService : MediaSessionService() {
  private var session: MediaSession? = null
  private val buttons = Buttons()
  override fun onCreate() { super.onCreate(); Audio.acquire(this); session = MediaSession.Builder(this, Audio.player).setCallback(buttons).build().also { addSession(it) }; Calls.register(this); Sleep.stopService = ::quit }
  private fun quit() {
    session?.let { removeSession(it) }
    stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
  }
  private inner class Buttons : MediaSession.Callback {
    val h = Handler(Looper.getMainLooper())
    private var count = 0
    private val act = Runnable {
      val p = Audio.playerOrNull() ?: run { count = 0; return@Runnable }
      val presses = count.coerceAtMost(3)
      when (Audio.prefs.getInt("press$presses", presses - 1)) { 0 -> if (p.playWhenReady || Audio.gap) { Audio.cancelGap(); p.pause() } else p.play(); 1 -> Audio.next(); else -> p.seekToPrevious() }
      count = 0
    }
    override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
      val e = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
      if (!Audio.prefs.getBoolean("head", false) || (e.keyCode != KeyEvent.KEYCODE_HEADSETHOOK && e.keyCode != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) return false
      if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) { count++; h.removeCallbacks(act); h.postDelayed(act, 500) }
      return true
    }
  }
  override fun onGetSession(info: MediaSession.ControllerInfo) = session
  override fun onDestroy() {
    buttons.h.removeCallbacksAndMessages(null)
    Sleep.cancel(); Sleep.stopService = null; Calls.unregister()
    Audio.handler.removeCallbacksAndMessages(null)
    Audio.resetVolume()
    session?.release(); session = null; Audio.drop(); super.onDestroy()
  }
}
