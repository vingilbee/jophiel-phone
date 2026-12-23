package expo.modules.jophielaudio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.nio.FloatBuffer
import java.nio.LongBuffer

private const val TAG = "JophielSpeech"

/** Silero VAD v5 (MIT, snakers4/silero-vad; assets/silero_vad.onnx): 512 samples at 16 kHz a step. */
private const val CHUNK = 512

/** The model reads the last 64 samples of the step before with each step. */
private const val CONTEXT = 64

/**
 * How likely the mic's audio is speech, 0–1, from a small speech model (Silero VAD) instead of
 * loudness: street noise is loud but isn't speech. Fed the same 16 kHz frames the app sends; it
 * answers with the probability of the newest complete 32 ms step, or null while the model isn't
 * loaded (or couldn't be): then the app falls back to its loudness VAD.
 *
 * Loaded once per process on its own thread. [push] and [reset] come from the capture thread (synchronized:
 * a restarted mic's old thread can overlap the new one for a frame).
 */
class SpeechDetector private constructor(private val session: OrtSession, private val env: OrtEnvironment) {
  private val window = FloatArray(CONTEXT + CHUNK)
  private var filled = 0
  private var state = FloatArray(2 * 128)
  private var latest: Float? = null

  /** Feeds one frame of 16-bit samples; the probability of the newest full step (null before the first). */
  @Synchronized fun push(frame: ShortArray, length: Int = frame.size): Float? {
    var i = 0
    while (i < length) {
      val take = minOf(CHUNK - filled, length - i)
      for (k in 0 until take) window[CONTEXT + filled + k] = frame[i + k] / 32768f
      filled += take
      i += take
      if (filled == CHUNK) {
        latest = run()
        // The step's tail is the next step's context.
        System.arraycopy(window, CHUNK, window, 0, CONTEXT)
        filled = 0
      }
    }
    return latest
  }

  /** A new stretch of audio (the mic opened again, unmuted): forget what came before. */
  @Synchronized fun reset() {
    window.fill(0f)
    state.fill(0f)
    filled = 0
    latest = null
  }

  private fun run(): Float? {
    return try {
      OnnxTensor.createTensor(env, FloatBuffer.wrap(window), longArrayOf(1, (CONTEXT + CHUNK).toLong())).use { input ->
        OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128)).use { stateIn ->
          OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(16_000)), longArrayOf()).use { sr ->
            session.run(mapOf("input" to input, "state" to stateIn, "sr" to sr)).use { out ->
              @Suppress("UNCHECKED_CAST")
              val prob = (out.get(0).value as Array<FloatArray>)[0][0]
              @Suppress("UNCHECKED_CAST")
              val next = out.get(1).value as Array<Array<FloatArray>>
              var j = 0
              for (a in next) for (b in a) for (v in b) state[j++] = v
              prob
            }
          }
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "speech model step failed", e)
      null
    }
  }

  companion object {
    @Volatile private var loaded: SpeechDetector? = null
    @Volatile private var loading = false

    /** The detector if it's loaded; never starts loading (no context needed: safe on the capture thread). */
    fun current(): SpeechDetector? = loaded

    /** The detector once loaded, else null (and loading begins, once per process). */
    fun get(context: Context): SpeechDetector? {
      loaded?.let { return it }
      synchronized(this) {
        if (loading) return null
        loading = true
      }
      val app = context.applicationContext
      Thread({
        try {
          val env = OrtEnvironment.getEnvironment()
          val bytes = app.assets.open("silero_vad.onnx").use { it.readBytes() }
          val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
          }
          loaded = SpeechDetector(env.createSession(bytes, options), env)
          Log.i(TAG, "speech model loaded")
        } catch (e: Throwable) {
          // Stays null: the app keeps its loudness VAD.
          Log.w(TAG, "speech model unavailable", e)
        }
      }, "jophiel-speech-load").start()
      return null
    }
  }
}
