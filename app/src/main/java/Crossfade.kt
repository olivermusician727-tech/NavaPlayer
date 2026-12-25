package com.example.player
import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.abs

/**
 * Overlaps two tracks. The main player, which the media session and the UI follow, moves to the
 * next track when the fade starts. A spare player plays the end of the old track while it fades out,
 * so nothing has to be handed over afterwards. All calls are on the main thread.
 */
object Crossfade {
  private var spare: ExoPlayer? = null
  private val dsp = Dsp()
  private val stretch = RubberBandAudioProcessor()
  private var item: MediaItem? = null
  private var start = 0L
  private var length = 0L
  private var fading = false
  /** True only while this object itself moves the main player. */
  var switching = false
    private set

  /** Called by the ticker while playing. True when it needs the fine 40 ms steps. */
  fun tick(c: Context, p: ExoPlayer): Boolean {
    if (fading) { step(p); return true }
    val dur = p.duration; val pos = p.currentPosition
    val current = p.currentMediaItem
    val len = minOf(Audio.prefs.getInt("fade", 3).coerceAtLeast(1) * 1000L, dur / 2)
    val from = dur - len
    // Without a next track, the normal fade-out applies.
    if (current == null || dur == C.TIME_UNSET || dur <= 0 || pos < from - 3000 || Sleep.waiting || Audio.b >= 0 || next(p) == null) {
      cancel(); return false
    }
    val armed = item
    if (armed == null) {
      if (pos < from - 500) arm(c, current, from, len)
      return true
    }
    if (armed != current || from != start) { cancel(); return true }
    if (pos >= start) {
      val s = spare
      if (s != null && pos - start <= 500 && s.playbackState == Player.STATE_READY && s.isCurrentMediaItemSeekable && abs(s.currentPosition - start) <= 500) begin(p, s)
      else cancel() // Not ready in time: this track fades out normally.
    }
    return true
  }

  private fun next(p: ExoPlayer): Int? = when {
    p.repeatMode == Player.REPEAT_MODE_ONE -> p.currentMediaItemIndex
    p.hasNextMediaItem() -> p.nextMediaItemIndex
    Audio.prefs.getBoolean("wrapFolder", false) && p.mediaItemCount > 0 -> Audio.firstIndex(p)
    else -> null
  }

  private fun arm(c: Context, track: MediaItem, from: Long, len: Long) {
    val s = spare ?: Audio.builder(c, dsp, stretch).setAudioAttributes(Audio.attributes, false).build().also { spare = it }
    val m = Audio.dsp
    dsp.eqOn = m.eqOn; dsp.gains = m.gains.copyOf(); dsp.target = m.target; dsp.smooth = m.smooth
    dsp.fxOn = m.fxOn; dsp.mix = m.mix; dsp.room = m.room; dsp.bass = m.bass; dsp.width = m.width; dsp.balance = m.balance
    stretch.speed = Audio.speed; stretch.pitch = Audio.pitch; stretch.preserveFormants = Audio.preserveFormants
    loadDevice(c, s)
    item = track; start = from; length = len
    s.volume = 0f; s.playWhenReady = false
    s.setMediaItem(track, from); s.prepare()
  }

  private fun begin(p: ExoPlayer, s: ExoPlayer) {
    val index = next(p) ?: return cancel()
    fading = true
    s.volume = Audio.duck; s.play()
    switching = true
    p.volume = 0f
    p.seekTo(index, 0)
    switching = false
  }

  private fun step(p: ExoPlayer) {
    val s = spare ?: return cancel()
    val half = if (p.duration > 0) p.duration / 2 else length
    val t = p.currentPosition.toFloat() / minOf(length, half).coerceAtLeast(1)
    if (t >= 1f || s.playbackState == Player.STATE_ENDED || s.playbackState == Player.STATE_IDLE) cancel()
    else s.volume = (1f - t.coerceAtLeast(0f)) * Audio.duck
  }

  fun setFormants(on: Boolean) { stretch.preserveFormants = on }

  /** Silences and idles the spare, and restores the main volume. */
  fun cancel() {
    if (item == null && !fading) return
    item = null; fading = false
    spare?.let { it.stop(); it.clearMediaItems() }
    Audio.applyVolume()
  }

  fun release() {
    item = null; fading = false
    spare?.release(); spare = null
  }
}
