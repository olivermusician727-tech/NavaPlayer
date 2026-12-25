package com.example.player
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal object RubberBandNative {
  val loaded = runCatching { System.loadLibrary("rubberband_jni") }.isSuccess
  external fun create(sampleRate: Int, channels: Int): Long
  external fun setTimeRatio(handle: Long, ratio: Double)
  external fun setPitchScale(handle: Long, scale: Double)
  external fun setFormantPreservation(handle: Long, enable: Boolean)
  external fun process(handle: Long, input: FloatArray, numFrames: Int, output: FloatArray, maxOutputFrames: Int, final: Boolean): Int
  external fun reset(handle: Long)
  external fun destroy(handle: Long)
}

/** Owns one native handle. Synchronized, and safe to call after close(). */
internal class Stretcher private constructor(private var handle: Long) {
  companion object {
    fun open(sampleRate: Int, channels: Int): Stretcher? {
      if (!RubberBandNative.loaded || sampleRate <= 0 || channels <= 0) return null
      val h = RubberBandNative.create(sampleRate, channels)
      return if (h != 0L) Stretcher(h) else null
    }
  }
  @Synchronized fun setTimeRatio(r: Double) { if (handle != 0L) RubberBandNative.setTimeRatio(handle, r) }
  @Synchronized fun setPitchScale(s: Double) { if (handle != 0L) RubberBandNative.setPitchScale(handle, s) }
  @Synchronized fun setFormantPreservation(on: Boolean) { if (handle != 0L) RubberBandNative.setFormantPreservation(handle, on) }
  @Synchronized fun process(input: FloatArray, frames: Int, output: FloatArray, max: Int, final: Boolean): Int =
    if (handle != 0L) RubberBandNative.process(handle, input, frames, output, max, final) else -1
  @Synchronized fun reset() { if (handle != 0L) RubberBandNative.reset(handle) }
  @Synchronized fun close() { if (handle != 0L) { RubberBandNative.destroy(handle); handle = 0L } }
}

/**
 * Speed and pitch for 16-bit PCM. Audio passes through untouched until either one leaves 1.0;
 * from then until the next flush it goes through Rubber Band.
 */
class RubberBandAudioProcessor : BaseAudioProcessor() {
  @Volatile var speed = 1f
  @Volatile var pitch = 1f
  @Volatile var preserveFormants = false
  private var appliedFormants = false

  private var stretcher: Stretcher? = null
  private var builtRate = 0
  private var builtChannels = 0
  private var engaged = false
  private var appliedSpeed = 1f
  private var appliedPitch = 1f
  private var floatsIn = FloatArray(0)
  private var floatsOut = FloatArray(0)
  private var pcm = ShortArray(8192)
  private var pcmSize = 0
  private var tail: ShortArray? = null

  /** From output frame [out] onward, each output frame covers [speed] input frames. */
  private class Mark(val out: Long, val media: Double, val speed: Float)
  private val marks = arrayListOf(Mark(0, 0.0, 1f))
  private var outFrames = 0L

  override fun onConfigure(inputAudioFormat: AudioFormat) =
    if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT && inputAudioFormat.sampleRate > 0 && inputAudioFormat.channelCount in 1..8)
      inputAudioFormat else AudioFormat.NOT_SET

  override fun onFlush() {
    val rate = inputAudioFormat.sampleRate; val channels = inputAudioFormat.channelCount
    if (rate != builtRate || channels != builtChannels) { stretcher?.close(); stretcher = null; builtRate = rate; builtChannels = channels }
    else stretcher?.reset()
    engaged = false; appliedSpeed = 1f; appliedPitch = 1f; tail = null; pcmSize = 0
    outFrames = 0; marks.clear(); marks.add(Mark(0, 0.0, 1f))
  }

  override fun onReset() { stretcher?.close(); stretcher = null; builtRate = 0; builtChannels = 0 }

  private fun mediaFrames(out: Double): Double {
    val m = marks.lastOrNull { it.out <= out } ?: marks.first()
    return m.media + (out - m.out) * m.speed
  }

  private fun mark(s: Float) { marks.add(Mark(outFrames, mediaFrames(outFrames.toDouble()), s)) }

  /** Media time covered by [playoutUs] of output since the last flush. Keeps the position right. */
  fun getMediaDuration(playoutUs: Long): Long {
    val rate = inputAudioFormat.sampleRate
    return if (rate <= 0) playoutUs else (mediaFrames(playoutUs * rate / 1e6) * 1e6 / rate).toLong()
  }

  private fun apply(st: Stretcher) {
    val s = speed; val p = pitch
    if (s != appliedSpeed) { st.setTimeRatio(1.0 / s); mark(s); appliedSpeed = s }
    if (p != appliedPitch) { st.setPitchScale(p.toDouble()); appliedPitch = p }
    val f = preserveFormants
    if (f != appliedFormants) { st.setFormantPreservation(f); appliedFormants = f }
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    if (!inputBuffer.hasRemaining()) return
    val n = inputAudioFormat.channelCount
    if (n <= 0 || inputAudioFormat.sampleRate <= 0) { inputBuffer.position(inputBuffer.limit()); return }
    val frames = inputBuffer.remaining() / (2 * n)
    if (!engaged && (speed != 1f || pitch != 1f)) {
      if (stretcher == null) stretcher = Stretcher.open(inputAudioFormat.sampleRate, n)
      stretcher?.let {
        it.reset(); it.setTimeRatio(1.0); it.setPitchScale(1.0)
        appliedFormants = preserveFormants; it.setFormantPreservation(appliedFormants)
        engaged = true
      }
    }
    val st = if (engaged) stretcher else null
    if (st == null) { // neutral, or the native library is unavailable: copy whole frames
      val end = inputBuffer.limit()
      val out = replaceOutputBuffer(frames * 2 * n)
      inputBuffer.limit(inputBuffer.position() + frames * 2 * n)
      out.put(inputBuffer).flip()
      inputBuffer.limit(end); inputBuffer.position(end)
      outFrames += frames
      return
    }
    apply(st)
    val count = frames * n
    if (floatsIn.size < count) floatsIn = FloatArray(count)
    for (i in 0 until count) floatsIn[i] = inputBuffer.short / 32768f
    inputBuffer.position(inputBuffer.limit()) // never leave a partial frame queued
    stretch(st, frames, false)
    emit(pcm, pcmSize)
  }

  /** Runs Rubber Band and collects everything it has ready into [pcm]. */
  private fun stretch(st: Stretcher, frames: Int, final: Boolean) {
    val n = inputAudioFormat.channelCount; val max = 4096
    if (floatsOut.size < max * n) floatsOut = FloatArray(max * n)
    pcmSize = 0
    var feed = frames
    do {
      val got = st.process(floatsIn, feed, floatsOut, max, final)
      feed = 0
      if (got < 0) { engaged = false; stretcher?.close(); stretcher = null; mark(1f); appliedSpeed = 1f; return }
      val count = got * n
      if (pcm.size < pcmSize + count) pcm = pcm.copyOf((pcmSize + count) * 2)
      for (i in 0 until count) pcm[pcmSize++] = (floatsOut[i] * 32768f).coerceIn(-32768f, 32767f).roundToInt().toShort()
      outFrames += got
    } while (got == max)
  }

  private fun emit(samples: ShortArray, size: Int) {
    if (size == 0) return
    val out = replaceOutputBuffer(size * 2)
    out.asShortBuffer().put(samples, 0, size)
    out.limit(size * 2)
  }

  // The tail is held until getOutput(), so it can't overwrite output that is still unread.
  override fun onQueueEndOfStream() {
    val st = if (engaged) stretcher else null
    if (st != null) { stretch(st, 0, true); if (pcmSize > 0) tail = pcm.copyOf(pcmSize) }
  }

  override fun getOutput(): ByteBuffer {
    if (!hasPendingOutput()) tail?.let { emit(it, it.size); tail = null }
    return super.getOutput()
  }

  override fun isEnded() = tail == null && super.isEnded()
}

/** Replaces DefaultAudioProcessorChain, which always appends Sonic. */
class StretchingChain(private val dsp: AudioProcessor, private val stretch: RubberBandAudioProcessor) : DefaultAudioSink.AudioProcessorChain {
  override fun getAudioProcessors(): Array<AudioProcessor> = arrayOf(dsp, stretch)
  override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters = PlaybackParameters.DEFAULT
  override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean) = false
  override fun getMediaDuration(playoutDuration: Long) = stretch.getMediaDuration(playoutDuration)
  override fun getSkippedOutputFrameCount() = (dsp as? Dsp)?.dropped ?: 0L
}
