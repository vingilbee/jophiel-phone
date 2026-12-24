package expo.modules.jophielaudio

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

private const val TAG = "JophielMicTest"
private const val RATE = 16_000
private const val READ_SAMPLES = 320

/** The mic has been the right one for this long before a recording counts (a Bluetooth link takes about a second). */
private const val STEADY_MS = 1_500L

/** Not the right mic after this long: ask for it another way, once. */
private const val INSIST_AFTER_MS = 3_000L

/** Then record whatever mic there is; the notes say which it was. */
private const val GIVE_UP_AFTER_MS = 7_000L

/**
 * The Mic test (Developer screen): the same sentences recorded several ways, one after the other, to hear
 * what the headphones' mic really delivers in noise and what Android's own processing does to it. Each
 * recording is a 16 kHz WAV in `mic_test/` with `mic_test.json` beside it (the mic really used, the source,
 * which effects were there and on). Only the newest test is kept. Nothing leaves the phone.
 *
 * As a call: one open mic while she talks through the headphones before each sentence, then a long quiet and
 * one more sentence. Seen on the S21 (2026-12-23): 3 s after her voice the mic goes to exact silence, which the
 * plain recordings never do. The steps that are as a call is now run its silent track (SilentOutput) too; one is
 * without it, to show the mic still dies there. Nothing here reopens a silent mic, so the recording shows it.
 */
internal object MicTest {
  const val FOLDER = "mic_test"
  const val NOTES = "mic_test.json"

  class Step(val key: String, val phoneMic: Boolean, val source: Int, val sourceName: String, val effects: Boolean, val silence: Boolean)

  /** In order; UNPROCESSED only where the phone has it. */
  fun steps(unprocessed: Boolean): List<Step> = listOfNotNull(
    Step("headphones_now", false, MediaRecorder.AudioSource.VOICE_COMMUNICATION, "VOICE_COMMUNICATION", true, true),
    Step("headphones_effects_off", false, MediaRecorder.AudioSource.VOICE_COMMUNICATION, "VOICE_COMMUNICATION", false, false),
    Step("headphones_recognition", false, MediaRecorder.AudioSource.VOICE_RECOGNITION, "VOICE_RECOGNITION", false, false),
    Step("headphones_unprocessed", false, MediaRecorder.AudioSource.UNPROCESSED, "UNPROCESSED", false, false).takeIf { unprocessed },
    Step("phone_now", true, MediaRecorder.AudioSource.VOICE_COMMUNICATION, "VOICE_COMMUNICATION", true, true),
  )

  /**
   * With her voice: a call without the silent track (the control), as a call is now, and the phone's own mic.
   * The control goes first: opened right after a recording with the silent track, its mic stayed alive although
   * the output slept (2026-12-23), so it proved nothing.
   */
  fun callSteps(): List<Step> = listOf(
    Step("headphones_no_silence", false, MediaRecorder.AudioSource.VOICE_COMMUNICATION, "VOICE_COMMUNICATION", true, false),
    Step("headphones_now", false, MediaRecorder.AudioSource.VOICE_COMMUNICATION, "VOICE_COMMUNICATION", true, true),
    Step("phone_now", true, MediaRecorder.AudioSource.VOICE_COMMUNICATION, "VOICE_COMMUNICATION", true, true),
  )

  /** One stretch of a recording: quiet, her voice, or a sentence to say. */
  class Part(val cue: Int, val ms: Int)

  const val CUE_QUIET = -1
  const val CUE_HER = -2

  /** Quiet, then the sentences one after the other. */
  fun plainScript(quietMs: Int, sentenceMs: Int, sentences: Int): List<Part> =
    listOf(Part(CUE_QUIET, quietMs)) + List(sentences) { Part(it, sentenceMs) }

  /** She talks before each sentence; at the end a long wait and the last sentence again. `herMs` is the most she takes. */
  fun callScript(quietMs: Int, sentenceMs: Int, sentences: Int, herMs: Int, waitMs: Int): List<Part> =
    listOf(Part(CUE_QUIET, quietMs)) +
      List(sentences) { listOf(Part(CUE_HER, herMs), Part(it, sentenceMs)) }.flatten() +
      listOf(Part(CUE_QUIET, waitMs), Part(sentences - 1, sentenceMs))

  fun rightMic(step: Step, type: Int?): Boolean = when {
    type == null -> false
    step.phoneMic -> type == AudioDeviceInfo.TYPE_BUILTIN_MIC
    else -> type != AudioDeviceInfo.TYPE_BUILTIN_MIC
  }

  fun samples(ms: Int): Int = (ms.toLong() * RATE / 1000).toInt()

  /** 16-bit mono PCM as a WAV file. */
  fun wav(pcm: ShortArray): ByteArray {
    val data = pcm.size * 2
    val out = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
    out.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
    out.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
    out.put("data".toByteArray()).putInt(data)
    for (sample in pcm) out.putShort(sample)
    return out.array()
  }

  /** What the module does for a step: its routing, and whether the test should stop. */
  interface Host {
    /** The mic for this step, asked for as a call would. */
    fun route(record: AudioRecord, step: Step)

    /** Android kept another mic: ask for it by name (or, for the phone's, move the output away). */
    fun insist(record: AudioRecord, step: Step)

    /** The silent track a call keeps playing; false if it didn't start. */
    fun startSilence(record: AudioRecord): Boolean

    fun silenceOn(): Boolean

    /** Her voice starts, as a reply on a call. */
    fun startHer()

    fun herTalking(): Boolean

    /** This recording is over: her voice's track and the silent one go with its mic. */
    fun stepDone()

    fun output(): String
    fun cancelled(): Boolean
    fun progress(step: Step, index: Int, total: Int, cue: Int?)
  }

  class Cancelled : Exception()

  /** Records every step and writes the files; the session is the caller's. Blocks for two to three minutes. */
  fun run(folder: File, kind: String, steps: List<Step>, sentences: List<String>, script: List<Part>, host: Host): JSONObject {
    folder.deleteRecursively()
    if (!folder.mkdirs()) throw IllegalStateException("no folder for the recordings")
    val notes = JSONObject()
      .put("startedAt", System.currentTimeMillis())
      .put("phone", "${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
      .put("sentences", JSONArray(sentences))
      .put("kind", kind)
    val recordings = JSONArray()
    steps.forEachIndexed { index, step ->
      host.progress(step, index, steps.size, null)
      recordings.put(record(folder, step, index, steps.size, script, host))
    }
    notes.put("recordings", recordings)
    File(folder, NOTES).writeText(notes.toString(2))
    return notes
  }

  @SuppressLint("MissingPermission") // the module asked before starting
  private fun record(folder: File, step: Step, index: Int, total: Int, script: List<Part>, host: Host): JSONObject {
    val minBuffer = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    val record = AudioRecord(step.source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuffer, READ_SAMPLES * 2 * 8))
    val effects = mutableListOf<AudioEffect>()
    try {
      if (record.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("${step.sourceName} did not open")
      val effectNotes = setEffects(record.audioSessionId, step.effects, effects)
      host.route(record, step)
      record.startRecording()
      if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IllegalStateException("another app has the mic")
      // Without it the recording would look like proof that the silent track doesn't help.
      if (step.silence && !host.startSilence(record)) throw IllegalStateException("the silent track did not start")

      settle(record, step, host)
      val startedOn = record.routedDevice
      val output = host.output()
      val system = system(record)
      val pcm = ShortArray(script.sumOf { samples(it.ms) })
      val parts = JSONArray()
      var at = 0
      for (part in script) {
        parts.put(JSONObject().put("at", at).put("cue", part.cue))
        host.progress(step, index, total, part.cue)
        val end = at + samples(part.ms)
        if (part.cue == CUE_HER) host.startHer()
        while (at < end) {
          at += read(record, pcm, at, end, host)
          // Your turn as soon as she's done.
          if (part.cue == CUE_HER && !host.herTalking()) break
        }
      }
      val name = "${index + 1}_${step.key}.wav"
      File(folder, name).writeBytes(wav(pcm.copyOf(at)))
      return JSONObject()
        .put("file", name)
        .put("key", step.key)
        .put("source", step.sourceName)
        .put("device", device(startedOn))
        .put("deviceAtEnd", device(record.routedDevice))
        .put("rightMic", rightMic(step, startedOn?.type) && record.routedDevice?.id == startedOn?.id)
        .put("output", output)
        .put("silence", host.silenceOn())
        .put("parts", parts)
        .put("effects", effectNotes)
        .put("android", system)
    } finally {
      host.stepDone()
      effects.forEach { it.release() }
      try {
        if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
      } catch (e: IllegalStateException) {
        Log.w(TAG, "stop failed", e)
      }
      record.release()
    }
  }

  /** Throws away what comes in until the right mic has been in use for a while. */
  private fun settle(record: AudioRecord, step: Step, host: Host) {
    val scratch = ShortArray(READ_SAMPLES)
    val started = SystemClock.elapsedRealtime()
    var rightSince = -1L
    var insisted = false
    while (true) {
      read(record, scratch, 0, scratch.size, host)
      val now = SystemClock.elapsedRealtime()
      if (rightMic(step, record.routedDevice?.type)) {
        if (rightSince < 0) rightSince = now
        if (now - rightSince >= STEADY_MS) return
      } else {
        rightSince = -1
        if (!insisted && now - started >= INSIST_AFTER_MS) {
          insisted = true
          host.insist(record, step)
        }
        if (now - started >= GIVE_UP_AFTER_MS) return
      }
    }
  }

  private fun read(record: AudioRecord, into: ShortArray, at: Int, end: Int, host: Host): Int {
    if (host.cancelled()) throw Cancelled()
    val got = record.read(into, at, min(READ_SAMPLES, end - at))
    if (got < 0) throw IllegalStateException("the mic stopped ($got)")
    if (got == 0) SystemClock.sleep(2)
    return got
  }

  /** Turns Android's three effects all on or all off, and says what became of each. */
  private fun setEffects(session: Int, on: Boolean, keep: MutableList<AudioEffect>): JSONObject {
    fun one(available: Boolean, create: () -> AudioEffect?): JSONObject {
      val note = JSONObject().put("available", available)
      if (!available) return note
      try {
        val effect = create() ?: return note.put("made", false)
        keep.add(effect)
        note.put("onAtFirst", effect.enabled)
        note.put("answer", effect.setEnabled(on))
        note.put("on", effect.enabled).put("control", effect.hasControl())
      } catch (e: Exception) {
        note.put("error", e.toString())
      }
      return note
    }
    return JSONObject()
      .put("echo", one(AcousticEchoCanceler.isAvailable()) { AcousticEchoCanceler.create(session) })
      .put("noise", one(NoiseSuppressor.isAvailable()) { NoiseSuppressor.create(session) })
      .put("gain", one(AutomaticGainControl.isAvailable()) { AutomaticGainControl.create(session) })
  }

  /** What Android says it's doing with this recording: its real source, the mic's own rate, the effects in place. */
  private fun system(record: AudioRecord): JSONObject {
    val note = JSONObject()
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return note
    try {
      val config = record.activeRecordingConfiguration ?: return note
      note.put("source", config.audioSource)
      note.put("micRate", config.format.sampleRate)
      note.put("micChannels", config.format.channelCount)
      note.put("silenced", config.isClientSilenced)
      note.put("effects", JSONArray(config.effects.map { "${it.name} (${it.implementor})" }))
      note.put("askedEffects", JSONArray(config.clientEffects.map { it.name }))
    } catch (e: Exception) {
      note.put("error", e.toString())
    }
    return note
  }

  private fun device(info: AudioDeviceInfo?): JSONObject {
    if (info == null) return JSONObject().put("mic", "none")
    return JSONObject()
      .put("mic", MicChoice.name(info.type))
      .put("name", info.productName?.toString() ?: "")
      .put("rates", JSONArray(info.sampleRates.toList()))
  }
}
