package expo.modules.jophielaudio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlin.math.max

private const val TAG = "JophielAudio"

/**
 * A streaming voice-call track with at least `bufferMs` of room, or null. Her reply, a line over it and
 * the silence that keeps the output awake are all built here, so they all play on the same output.
 */
internal fun buildVoiceTrack(sampleRate: Int, session: Int?, bufferMs: Int): AudioTrack? {
  val attributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .build()
  val format = AudioFormat.Builder()
    .setSampleRate(sampleRate)
    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
    .build()
  val minBuffer = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
  val builder = AudioTrack.Builder()
    .setAudioAttributes(attributes)
    .setAudioFormat(format)
    .setTransferMode(AudioTrack.MODE_STREAM)
    .setBufferSizeInBytes(max(minBuffer * 2, sampleRate * bufferMs / 1000 * 2))
  // Same session as the recorder: the echo canceller gets her voice as its reference.
  session?.let { builder.setSessionId(it) }
  val created = try {
    builder.build()
  } catch (e: Exception) {
    Log.w(TAG, "AudioTrack build failed", e)
    null
  }
  if (created == null || created.state != AudioTrack.STATE_INITIALIZED) {
    created?.release()
    return null
  }
  return created
}
