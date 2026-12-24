package expo.modules.jophielaudio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import expo.modules.kotlin.Promise
import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val TAG = "JophielAudio"

/** Whisper's rate; the web app captures at the same rate. */
private const val CAPTURE_RATE = 16_000

/** 20 ms frames: 50 events a second over the bridge. */
private const val FRAME_SAMPLES = 320

/** Output level is measured over blocks of this long, keyed by their frame position. */
private const val LEVEL_BLOCK_MS = 20

/** Queue empty, audio still unplayed and the head not moving for this long: pad with silence. */
private const val STALL_PAD_AFTER_MS = 150L

/** How long Android gets to settle on a mic (a Bluetooth link takes about a second) before it's looked at. */
private const val MIC_SETTLE_MS = 1_500L

/** A line whose playback head hasn't moved for this long never will (the output went away): end it. */
private const val LINE_STALL_MS = 2_000L

/**
 * Voice audio for Jophiel: microphone capture and reply playback in one Android voice-communication
 * session. Capture and playback have to live together: only then does Android's echo canceller have
 * her voice as its reference and remove it from the mic, which is what keeps barge-in from firing
 * on her own voice.
 *
 * Always a voice call, headphones included (owner's choice, 2026-11-21): only call mode lets a
 * Bluetooth earbud's mic work (SCO), at the price of Android's narrower call audio.
 *
 * A second track plays one short line at a time over the reply (live guidance: "left here"): the
 * reply is held where it is while the line plays and goes on from the same sample after it. The hold
 * is separate from `pause` (the user talking over her), so each ends on its own.
 *
 * JS owns all the logic (VAD, barge-in, segments, jitter cushion); this module only moves audio and
 * reports clocks and levels. Which mic listens is the user's choice (MicChoice) and what Android really uses is
 * reported. While the mic is open a silent track keeps the output awake (SilentOutput), and a mic that goes
 * dead all the same is reopened (DeadMicWatch). Positions are in frames of the current playback track, counted
 * from when it was created; `stopPlayback` releases the track, so the next reply starts again from 0.
 */
class JophielAudioModule : Module() {
  private val lock = ReentrantLock()
  private val wake = lock.newCondition()
  private val mainHandler = Handler(Looper.getMainLooper())

  private val context: Context
    get() = appContext.reactContext ?: throw Exceptions.ReactContextLost()

  private val audioManager: AudioManager
    get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

  // ---- Session: communication mode, audio focus, routing ----

  private var sessionActive = false
  private var focusRequest: AudioFocusRequest? = null
  private var previousMode = AudioManager.MODE_NORMAL
  private var route = "none"
  private var scoStarted = false

  /** Phase 5: set when a call or another app took the audio, so its return can be reported. */
  @Volatile private var focusLost = false

  private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
    // A call or another app took the audio. Ducking (a notification sound) is not a reason to stop.
    if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
      focusLost = true
      lock.withLock { silence.stop() }
      emit("onInterrupted", Bundle().apply { putString("reason", "focus_lost") })
    } else if (change == AudioManager.AUDIOFOCUS_GAIN && focusLost) {
      focusLost = false
      regainSession()
    }
  }

  private val deviceCallback = object : AudioDeviceCallback() {
    override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = applyRoute()
    override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = applyRoute()
  }

  // ---- Capture ----

  private var recorder: AudioRecord? = null
  private val effects = mutableListOf<AudioEffect>()
  private var readerThread: Thread? = null

  @Volatile private var captureGeneration = 0

  @Volatile private var muted = false

  /** Set when the speech model's memory of earlier audio should go (unmuted); the capture thread clears it. */
  @Volatile private var speechReset = false

  /** Runs while the mic is open, muted or not: an output that falls asleep takes the mic with it. */
  private val silence = SilentOutput()

  /** The safety net under it: when to reopen a mic that went dead all the same. */
  private val deadMic = DeadMicWatch()

  /** Which mic was asked for, and what Android made of it. */
  private val mic = MicChoice()

  /** The mic really in use, as last reported to JS. */
  private var input = "none"
  private var inputRefused = false

  private val routingListener = AudioRouting.OnRoutingChangedListener { lookAtMicSoon() }
  private val micLook = Runnable { lookAtMic() }

  /** The Mic test (Developer screen) has the mic: it and a call never run together. */
  @Volatile private var micTestOn = false

  @Volatile private var micTestStop = false

  /** Her voice in the Mic test, and the test's recorder session: it plays on it, as a reply plays on the call's. */
  private var micTestVoice: Pair<ByteArray, Int>? = null
  private var micTestSession: Int? = null

  // ---- Playback ----

  private var track: AudioTrack? = null
  private var trackRate = 0
  private var paused = false
  private var writerThread: Thread? = null

  @Volatile private var playbackGeneration = 0

  /** Blocks waiting to be written, in order. Lead-in silence is a block of zeros. */
  private val queue = ArrayDeque<ShortArray>()

  /** Frame position right after the last queued block. */
  private var acceptedEnd = 0L

  /** Frames handed to the track so far. */
  private var writtenEnd = 0L
  private var drainedSent = true

  private class LevelBlock(val start: Long, val end: Long, val rms: Double)

  private val levels = ArrayDeque<LevelBlock>()

  // ---- A line over the reply ----

  private var lineTrack: AudioTrack? = null

  /** The line playing now (or the last one): what `playLine` returned and `onLineEnded` carries. */
  private var lineToken = 0
  private var lineSamples = ShortArray(0)
  private var lineRate = 0

  /** The reply waits: a line is playing, or the short gap after it. */
  private var heldForLine = false

  // ---- Phase 5: the call's clock, and the call service ----

  /**
   * JS timers stop with the app in the background (RN drives them from the display's vsync). The
   * voice loop's timers run here instead, on their own thread; the call's wake lock keeps the CPU up.
   */
  private var clockThread: HandlerThread? = null
  private var clockHandler: Handler? = null
  private val timers = HashMap<Int, Runnable>()

  private val callListener = object : VoiceCallService.Listener {
    override fun onCallAction(action: String) {
      emit("onCallAction", Bundle().apply { putString("action", action) })
    }

    override fun onCallEnded(reason: String) {
      emit("onCallEnded", Bundle().apply { putString("reason", reason) })
    }

    override fun onServiceStateChanged(running: Boolean) {
      emit("onCallServiceState", Bundle().apply { putBoolean("running", running) })
    }
  }

  override fun definition() = ModuleDefinition {
    Name("JophielAudio")

    Events(
      "onFrame",
      "onPlaybackDrained",
      "onLineEnded",
      "onInterrupted",
      "onRouteChanged",
      "onInputChanged",
      "onFocusRegained",
      "onTimer",
      "onCallAction",
      "onCallEnded",
      "onCallServiceState",
      "onMicTest",
    )

    OnCreate {
      VoiceCallService.listener = callListener
      SpeechDetector.get(context) // starts loading the speech model off the main thread
    }

    /** Fires `onTimer(id)` once after `ms`, on a native thread that keeps going in the background. */
    Function("setTimer") { id: Int, ms: Double ->
      setTimerInternal(id, ms.toLong())
    }

    Function("clearTimer") { id: Int ->
      synchronized(timers) {
        timers.remove(id)?.let { clockHandler?.removeCallbacks(it) }
      }
    }

    /** Start the call service. Only while the app is visible: Android 14 refuses it later. */
    Function("startCallService") {
      try {
        VoiceCallService.start(context)
        return@Function true
      } catch (e: Exception) {
        Log.w(TAG, "call service not started", e)
        return@Function false
      }
    }

    Function("stopCallService") {
      VoiceCallService.stop(context)
    }

    Function("isCallServiceRunning") {
      return@Function VoiceCallService.isRunning
    }

    /** The call notification: state in words, the one context action (interrupt / talk / none), mute. */
    Function("updateCallNotification") { text: String, primary: String?, isMuted: Boolean ->
      VoiceCallService.update(context, VoiceCallService.Display(text, primary, isMuted))
    }

    /** A note after the call ended by itself in the background. */
    Function("showCallEndedNotification") { text: String ->
      VoiceCallService.showEnded(context, text)
    }

    /** Opens the mic (and the voice session). Resolves with the capture sample rate. */
    AsyncFunction("startCapture") {
      return@AsyncFunction startCaptureInternal()
    }

    Function("stopCapture") {
      stopCaptureInternal()
      lock.withLock { endSessionIfIdle() }
    }

    /** Stop delivering frames without tearing the mic down. */
    Function("setMuted") { value: Boolean ->
      // Unmuted: the speech model starts fresh (the capture thread resets it).
      if (muted && !value) speechReset = true
      muted = value
    }

    Function("isCapturing") {
      return@Function lock.withLock {
        recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING
      }
    }

    /**
     * Queue 16-bit mono PCM (little endian) at `sampleRate`, after `leadFrames` of silence.
     * Returns the frame position where the audio itself starts, or -1 if nothing was queued.
     */
    Function("enqueue") { pcm: ByteArray, sampleRate: Int, leadFrames: Int ->
      return@Function enqueueInternal(pcm, sampleRate, leadFrames)
    }

    /** Freeze playback where it is, keeping everything queued (the hold). */
    Function("pause") {
      lock.withLock {
        paused = true
        try {
          track?.pause()
        } catch (e: IllegalStateException) {
          Log.w(TAG, "pause failed", e)
        }
      }
    }

    Function("resume") {
      lock.withLock {
        if (!paused) return@withLock
        paused = false
        try {
          if (!haltedLocked()) track?.play()
        } catch (e: IllegalStateException) {
          Log.w(TAG, "resume failed", e)
        }
        wake.signalAll()
      }
    }

    /**
     * Play one whole line now, over the reply: it's held where it is and goes on `gapMs` after the
     * line. A line still playing is replaced. Returns the line's token, or -1 if it can't play.
     */
    Function("playLine") { pcm: ByteArray, sampleRate: Int, gapMs: Int ->
      return@Function playLineInternal(pcm, sampleRate, gapMs)
    }

    /** Cut the line off (no `onLineEnded`) and let the reply go on. Returns the frames of it that played. */
    Function("stopLine") {
      return@Function lock.withLock {
        val played = linePlayedLocked()
        stopLineLocked()
        releaseLineHoldLocked()
        endSessionIfIdle()
        played.toDouble()
      }
    }

    /** RMS (0–1) of the line playing right now; 0 with none. */
    Function("lineLevel") {
      return@Function lock.withLock { lineLevelLocked() }
    }

    /** Immediate and total: everything queued and playing is dropped (barge-in). */
    Function("stopPlayback") {
      lock.withLock {
        releaseTrackLocked()
        endSessionIfIdle()
      }
    }

    /** The playback clock: frames of the current track that have actually played. */
    Function("playedFrames") {
      return@Function lock.withLock { headLocked().toDouble() }
    }

    /** RMS (0–1) of the audio playing right now; 0 when paused or silent. */
    Function("level") {
      return@Function lock.withLock { levelLocked() }
    }

    Function("route") {
      return@Function lock.withLock { route }
    }

    /** Which mic calls listen with: "auto", "phone" or "headset" (see MicChoice). Also during a call. */
    Function("setMicrophone") { choice: String ->
      lock.withLock { if (mic.choose(choice)) applyRouteLocked() }
    }

    /** The mic really in use ("none" without one). */
    Function("input") {
      return@Function lock.withLock { recorder?.routedDevice?.let { MicChoice.name(it.type) } ?: input }
    }

    /**
     * The Mic test: `sentences` recorded several ways (see MicTest), outside a call. Progress comes as
     * `onMicTest`; resolves with the notes (JSON text), or null if it was stopped.
     */
    AsyncFunction("runMicTest") { sentences: List<String>, quietMs: Int, sentenceMs: Int, promise: Promise ->
      runMicTestInternal("plain", null, MicTest.plainScript(quietMs, sentenceMs, sentences.size), sentences, promise)
    }

    /** The Mic test as a call: `her` (16-bit mono PCM) plays before each sentence, on the same open mic. */
    AsyncFunction("runCallMicTest") { sentences: List<String>, quietMs: Int, sentenceMs: Int, waitMs: Int, her: ByteArray, sampleRate: Int, promise: Promise ->
      if (her.size < 2 || sampleRate <= 0) throw CodedException("ERR_MIC_TEST", "There's nothing to play.", null)
      // Up to three seconds more than the clip: a Bluetooth output starts late.
      val herMs = (her.size / 2 * 1000L / sampleRate).toInt() + 3_000
      runMicTestInternal("call", her to sampleRate, MicTest.callScript(quietMs, sentenceMs, sentences.size, herMs, waitMs), sentences, promise)
    }

    /** Stop the Mic test; what it recorded so far is deleted. */
    Function("stopMicTest") {
      micTestStop = true
    }

    /** The newest Mic test's notes (JSON text), or null with none. */
    Function("savedMicTest") {
      return@Function micTestFolder()?.let { File(it, MicTest.NOTES) }?.takeIf { !micTestOn && it.isFile }?.readText()
    }

    /** Deletes the recordings. False if some are left (or a test is running). */
    Function("deleteMicTest") {
      val folder = micTestFolder()
      return@Function !micTestOn && (folder == null || !folder.exists() || folder.deleteRecursively())
    }

    /** Stop capture and playback and give the audio mode and focus back. */
    Function("endSession") {
      stopCaptureInternal()
      lock.withLock {
        stopLineLocked()
        heldForLine = false
        releaseTrackLocked()
        endSessionIfIdle()
      }
    }

    OnDestroy {
      micTestStop = true
      // The call lives in JS; with JS gone (reload, process ending) nothing is left to own it.
      if (VoiceCallService.listener === callListener) VoiceCallService.listener = null
      try {
        appContext.reactContext?.let { VoiceCallService.stop(it) }
      } catch (e: Exception) {
        Log.w(TAG, "call service stop failed", e)
      }
      synchronized(timers) {
        timers.clear()
        clockThread?.quitSafely()
        clockThread = null
        clockHandler = null
      }
      stopCaptureInternal()
      lock.withLock {
        stopLineLocked()
        heldForLine = false
        releaseTrackLocked()
        endSessionIfIdle()
      }
    }
  }

  private fun emit(name: String, body: Bundle) {
    try {
      sendEvent(name, body)
    } catch (e: Throwable) {
      // The JS side may be gone (reload); nothing to tell.
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Clock (phase 5)

  private fun setTimerInternal(id: Int, ms: Long) {
    synchronized(timers) {
      val handler = clockHandler ?: run {
        val thread = HandlerThread("jophiel-clock").also { it.start() }
        clockThread = thread
        Handler(thread.looper).also { clockHandler = it }
      }
      timers.remove(id)?.let { handler.removeCallbacks(it) }
      val runnable = object : Runnable {
        override fun run() {
          synchronized(timers) {
            if (timers[id] !== this) return
            timers.remove(id)
          }
          emit("onTimer", Bundle().apply { putInt("id", id) })
        }
      }
      timers[id] = runnable
      handler.postDelayed(runnable, max(0L, ms))
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Session

  /** Called with the lock held. Throws when another app (a call) holds the audio. */
  private fun beginSessionLocked() {
    if (sessionActive) return
    val manager = audioManager
    val attributes = AudioAttributes.Builder()
      .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
      .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
      .build()
    val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
      .setAudioAttributes(attributes)
      .setAcceptsDelayedFocusGain(false)
      .setOnAudioFocusChangeListener(focusListener, mainHandler)
      .build()
    if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
      throw CodedException("ERR_AUDIO_BUSY", "Another app is using the audio (a call?).", null)
    }
    focusRequest = request
    previousMode = manager.mode
    manager.mode = AudioManager.MODE_IN_COMMUNICATION
    sessionActive = true
    manager.registerAudioDeviceCallback(deviceCallback, mainHandler)
    applyRouteLocked()
  }

  /** Called with the lock held: once neither capture nor playback is running, give everything back. */
  private fun endSessionIfIdle() {
    if (!sessionActive || recorder != null || track != null || lineTrack != null || micTestOn) return
    val manager = audioManager
    sessionActive = false
    try {
      manager.unregisterAudioDeviceCallback(deviceCallback)
    } catch (e: Exception) {
      Log.w(TAG, "unregister device callback failed", e)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      manager.clearCommunicationDevice()
    } else {
      @Suppress("DEPRECATION")
      manager.isSpeakerphoneOn = false
      if (scoStarted) {
        @Suppress("DEPRECATION")
        manager.stopBluetoothSco()
        @Suppress("DEPRECATION")
        manager.isBluetoothScoOn = false
      }
    }
    scoStarted = false
    manager.mode = if (previousMode == AudioManager.MODE_IN_COMMUNICATION) AudioManager.MODE_NORMAL else previousMode
    focusRequest?.let { manager.abandonAudioFocusRequest(it) }
    focusRequest = null
    focusLost = false
    setRouteLocked("none")
    mic.callEnded()
    setInputLocked("none")
  }

  /**
   * Phase 5: the audio came back after a phone call (or another app). The call may have left the
   * audio mode and routing changed, and the mic silenced: take call mode back, route again, reopen
   * the mic, then tell JS so it listens again.
   */
  private fun regainSession() {
    val hadMic: Boolean
    lock.withLock {
      if (!sessionActive) return
      audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
      applyRouteLocked()
      hadMic = recorder != null
    }
    if (hadMic) {
      stopCaptureInternal()
      deadMic.reset()
      try {
        startCaptureInternal(reopen = true)
      } catch (e: Exception) {
        Log.w(TAG, "mic restart after focus failed", e)
        lock.withLock { endSessionIfIdle() }
        emit("onInterrupted", Bundle().apply { putString("reason", "mic_lost") })
        return
      }
    }
    emit("onFocusRegained", Bundle())
  }

  private fun applyRoute() {
    lock.withLock { applyRouteLocked() }
  }

  /**
   * Loudspeaker by default; wired or Bluetooth headphones take over while connected. In
   * communication mode Android would otherwise use the earpiece.
   */
  private fun applyRouteLocked() {
    if (!sessionActive) return
    val manager = audioManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val devices = manager.availableCommunicationDevices
      val type = mic.output(devices.map { it.type })
      val chosen = devices.firstOrNull { it.type == type }
      if (chosen != null) {
        if (manager.communicationDevice?.id != chosen.id && !manager.setCommunicationDevice(chosen)) {
          Log.w(TAG, "setCommunicationDevice(${chosen.type}) refused")
        }
        setRouteLocked(routeName(chosen.type))
      } else {
        setRouteLocked(routeName(manager.communicationDevice?.type ?: AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
      }
    } else {
      val type = mic.output(manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type })
      val wired = type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
        type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
        type == AudioDeviceInfo.TYPE_USB_HEADSET
      val bluetooth = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
      @Suppress("DEPRECATION")
      when {
        wired -> {
          manager.isSpeakerphoneOn = false
          setRouteLocked("headphones")
        }
        bluetooth -> {
          manager.isSpeakerphoneOn = false
          if (!scoStarted) {
            manager.startBluetoothSco()
            manager.isBluetoothScoOn = true
            scoStarted = true
          }
          setRouteLocked("bluetooth")
        }
        else -> {
          if (scoStarted) {
            manager.stopBluetoothSco()
            manager.isBluetoothScoOn = false
            scoStarted = false
          }
          manager.isSpeakerphoneOn = true
          setRouteLocked("speaker")
        }
      }
    }
    recorder?.let { askForMicLocked(it) }
  }

  /** Called with the lock held. Ask Android for the chosen mic; whether it agrees is looked at after. */
  private fun askForMicLocked(record: AudioRecord) {
    val devices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
    val type = mic.input(devices.map { it.type })
    val wanted = if (type == null) null else devices.firstOrNull { it.type == type }
    if (record.preferredDevice?.id != wanted?.id && !record.setPreferredDevice(wanted)) {
      Log.w(TAG, "setPreferredDevice(${wanted?.type}) refused")
    }
    lookAtMicSoon()
  }

  private fun lookAtMicSoon() {
    mainHandler.removeCallbacks(micLook)
    mainHandler.postDelayed(micLook, MIC_SETTLE_MS)
  }

  /** Which mic is really in use: report it, and if it isn't the one asked for, use the loudspeaker. */
  private fun lookAtMic() {
    lock.withLock {
      val inUse = recorder?.routedDevice ?: return
      if (mic.settled(inUse.type)) {
        Log.w(TAG, "mic: asked for the phone's, Android uses ${MicChoice.name(inUse.type)}: her voice to the speaker")
        applyRouteLocked()
      }
      setInputLocked(MicChoice.name(inUse.type))
    }
  }

  private fun setInputLocked(next: String) {
    if (input == next && inputRefused == mic.refused) return
    input = next
    inputRefused = mic.refused
    emit("onInputChanged", Bundle().apply { putString("input", next); putBoolean("refused", inputRefused) })
  }

  private fun routeName(type: Int): String = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "bluetooth"
    else -> "headphones"
  }

  private fun setRouteLocked(next: String) {
    if (route == next) return
    route = next
    emit("onRouteChanged", Bundle().apply { putString("route", next) })
  }

  // ---------------------------------------------------------------------------------------------
  // Capture

  /** `reopen`: the same call goes on with a new recorder, muted if it was. */
  @SuppressLint("MissingPermission")
  private fun startCaptureInternal(reopen: Boolean = false): Int {
    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      throw CodedException("ERR_MIC_PERMISSION", "Microphone permission denied.", null)
    }
    lock.withLock {
      if (recorder != null) return CAPTURE_RATE
      if (micTestOn) throw CodedException("ERR_MIC_START", "The Mic test is using the microphone.", null)
      beginSessionLocked()
      val minBuffer = AudioRecord.getMinBufferSize(CAPTURE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
      val bufferBytes = max(minBuffer, FRAME_SAMPLES * 2 * 8)
      val record = try {
        AudioRecord(
          MediaRecorder.AudioSource.VOICE_COMMUNICATION,
          CAPTURE_RATE,
          AudioFormat.CHANNEL_IN_MONO,
          AudioFormat.ENCODING_PCM_16BIT,
          bufferBytes,
        )
      } catch (e: Exception) {
        endSessionIfIdle()
        throw CodedException("ERR_MIC_START", "Could not start the microphone.", e)
      }
      if (record.state != AudioRecord.STATE_INITIALIZED) {
        record.release()
        endSessionIfIdle()
        throw CodedException("ERR_MIC_START", "Could not start the microphone.", null)
      }
      attachEffects(record.audioSessionId)
      askForMicLocked(record)
      record.addOnRoutingChangedListener(routingListener, mainHandler)
      try {
        record.startRecording()
      } catch (e: IllegalStateException) {
        releaseEffects()
        record.release()
        endSessionIfIdle()
        throw CodedException("ERR_MIC_START", "Could not start the microphone.", e)
      }
      if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
        // Another app holds the mic.
        releaseEffects()
        record.release()
        endSessionIfIdle()
        throw CodedException("ERR_MIC_START", "Could not start the microphone.", null)
      }
      recorder = record
      if (!reopen) {
        muted = false
        deadMic.reset()
      }
      // Not over a phone call or another app; regainSession comes back here.
      if (!focusLost) silence.start(record.audioSessionId)
      val generation = ++captureGeneration
      readerThread = Thread({ readLoop(record, generation) }, "jophiel-audio-capture").also { it.start() }
    }
    return CAPTURE_RATE
  }

  /** The counterpart of the browser's echoCancellation / noiseSuppression / autoGainControl. */
  private fun attachEffects(sessionId: Int) {
    try {
      if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId)?.let { it.enabled = true; effects.add(it) }
      if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId)?.let { it.enabled = true; effects.add(it) }
      if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sessionId)?.let { it.enabled = true; effects.add(it) }
    } catch (e: Exception) {
      Log.w(TAG, "audio effects unavailable", e)
    }
  }

  private fun releaseEffects() {
    effects.forEach {
      try {
        it.release()
      } catch (e: Exception) {
        Log.w(TAG, "effect release failed", e)
      }
    }
    effects.clear()
  }

  private fun readLoop(record: AudioRecord, generation: Int) {
    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
    val frame = ShortArray(FRAME_SAMPLES)
    val bytes = ByteArray(FRAME_SAMPLES * 2)
    var zeroWhilePlaying = 0
    // For the log: how long this mic has been open, and how much of that was real sound.
    var frames = 0
    var soundFrames = 0
    // A new mic: the speech model starts from nothing.
    SpeechDetector.current()?.reset()
    while (captureGeneration == generation) {
      var filled = 0
      while (filled < FRAME_SAMPLES) {
        val read = try {
          record.read(frame, filled, FRAME_SAMPLES - filled)
        } catch (e: Exception) {
          AudioRecord.ERROR_INVALID_OPERATION
        }
        if (captureGeneration != generation) return
        if (read < 0) {
          emit("onInterrupted", Bundle().apply { putString("reason", "mic_lost") })
          return
        }
        if (read == 0) SystemClock.sleep(2)
        filled += read
      }
      // Dead-mic watchdog (DeadMicWatch). Counted even when muted: the mic is still open.
      var allZero = true
      for (i in 0 until FRAME_SAMPLES) {
        if (frame[i].toInt() != 0) {
          allZero = false
          break
        }
      }
      val playing = herVoicePlaying()
      frames++
      if (!allZero) {
        if (soundFrames++ == 0) Log.i(TAG, "mic: first sound ${frames * 20} ms after opening (route=$route)")
        if (zeroWhilePlaying > 0) Log.i(TAG, "mic: ${zeroWhilePlaying * 20} ms of exact silence while she played (route=$route)")
        zeroWhilePlaying = 0
      } else if (playing == true) {
        // Her voice is playing: some Bluetooth headsets mute their mic meanwhile.
        zeroWhilePlaying++
      }
      // Paused for a phone call or another app: Android itself silences the mic then.
      val away = focusLost && muted
      if (!away && deadMic.frame(allZero, playing)) {
        Log.w(TAG, "mic: exact silence; open for ${frames * 20} ms, ${soundFrames * 20} ms of it sound")
        mainHandler.post { restartDeadMic(generation) }
      }
      if (muted) continue
      // Same RMS as the web worklet: samples scaled to -1…1.
      var sumSquares = 0.0
      for (i in 0 until FRAME_SAMPLES) {
        val sample = frame[i].toInt()
        val scaled = sample / 32768.0
        sumSquares += scaled * scaled
        bytes[2 * i] = (sample and 0xff).toByte()
        bytes[2 * i + 1] = ((sample shr 8) and 0xff).toByte()
      }
      val rms = sqrt(sumSquares / FRAME_SAMPLES)
      val detector = SpeechDetector.current()
      if (speechReset) {
        speechReset = false
        detector?.reset()
      }
      val speech = detector?.push(frame)
      emit(
        "onFrame",
        Bundle().apply {
          putString("pcm", Base64.encodeToString(bytes, Base64.NO_WRAP))
          putDouble("rms", rms)
          // Absent while the speech model isn't loaded: the app's loudness VAD decides.
          if (speech != null) putDouble("speech", speech.toDouble())
        },
      )
    }
  }

  /**
   * From the capture thread, which must never wait on the lock (stopCapture holds it while joining
   * that thread): null when the lock is busy.
   */
  private fun herVoicePlaying(): Boolean? {
    if (!lock.tryLock()) return null
    try {
      return lineTrack != null || (track != null && !playbackIdleLocked())
    } finally {
      lock.unlock()
    }
  }

  /** Called with the lock held. Nothing queued and everything written has played. */
  private fun playbackIdleLocked(): Boolean = !haltedLocked() && queue.isEmpty() && headLocked() >= writtenEnd

  /** Called with the lock held. The reply isn't moving: the user is talking over her, or a line plays. */
  private fun haltedLocked(): Boolean = paused || heldForLine

  /** The mic went dead (exact zeros): close it and open it again, same session. */
  private fun restartDeadMic(generation: Int) {
    if (captureGeneration != generation) return
    Log.w(TAG, "mic: reopening it (route=$route, silent output on=${silence.on})")
    stopCaptureInternal()
    try {
      startCaptureInternal(reopen = true)
    } catch (e: Exception) {
      Log.w(TAG, "mic restart failed", e)
      lock.withLock { endSessionIfIdle() }
      emit("onInterrupted", Bundle().apply { putString("reason", "mic_lost") })
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Mic test

  private fun micTestFolder(): File? = context.getExternalFilesDir(null)?.let { File(it, MicTest.FOLDER) }

  private fun runMicTestInternal(kind: String, her: Pair<ByteArray, Int>?, script: List<MicTest.Part>, sentences: List<String>, promise: Promise) {
    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      throw CodedException("ERR_MIC_PERMISSION", "Microphone permission denied.", null)
    }
    val folder = micTestFolder() ?: throw CodedException("ERR_MIC_TEST", "No place to keep the recordings.", null)
    val previous: String
    lock.withLock {
      if (recorder != null || track != null || lineTrack != null || micTestOn) {
        throw CodedException("ERR_MIC_TEST", "End the voice call first.", null)
      }
      previous = mic.choice
      beginSessionLocked()
      micTestStop = false
      micTestVoice = her
      micTestOn = true
    }
    val unprocessed = audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
    Thread({
      Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
      var notes: JSONObject? = null
      var problem: Exception? = null
      try {
        if (headphones() == null) throw IllegalStateException("No headphones with a microphone are connected.")
        val steps = if (her == null) MicTest.steps(unprocessed) else MicTest.callSteps()
        notes = MicTest.run(folder, kind, steps, sentences, script, micTestHost)
      } catch (e: Exception) {
        if (e !is MicTest.Cancelled) {
          Log.w(TAG, "mic test failed", e)
          problem = e
        }
        // Half a test is no test.
        folder.deleteRecursively()
      }
      lock.withLock {
        micTestOn = false
        micTestVoice = null
        mic.choose(previous)
        endSessionIfIdle()
      }
      if (problem != null) promise.reject("ERR_MIC_TEST", problem.message ?: "The Mic test failed.", problem)
      else promise.resolve(notes?.toString())
    }, "jophiel-mic-test").start()
  }

  private fun headphones(): AudioDeviceInfo? =
    audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
      it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
    }

  /** Routes each step exactly as a call would (the same MicChoice and routing). */
  private val micTestHost = object : MicTest.Host {
    override fun route(record: AudioRecord, step: MicTest.Step) = lock.withLock {
      micTestSession = record.audioSessionId
      mic.choose(if (step.phoneMic) "phone" else "auto")
      applyRouteLocked()
      askForMicLocked(record)
    }

    override fun insist(record: AudioRecord, step: MicTest.Step) = lock.withLock {
      if (step.phoneMic) record.routedDevice?.let { mic.settled(it.type) } else mic.choose("headset")
      applyRouteLocked()
      askForMicLocked(record)
    }

    override fun startSilence(record: AudioRecord): Boolean = lock.withLock {
      if (!focusLost) silence.start(record.audioSessionId)
      silence.on
    }

    override fun silenceOn() = silence.on

    override fun startHer() {
      val (pcm, rate) = micTestVoice ?: throw IllegalStateException("no voice to play")
      if (enqueueInternal(pcm, rate, rate / 10) < 0) throw IllegalStateException("her voice did not play")
    }

    override fun herTalking() = lock.withLock { track != null && !playbackIdleLocked() }

    override fun stepDone() = lock.withLock {
      silence.stop()
      releaseTrackLocked()
      micTestSession = null
    }

    override fun output() = lock.withLock { route }

    override fun cancelled() = micTestStop || focusLost

    override fun progress(step: MicTest.Step, index: Int, total: Int, cue: Int?) = emit(
      "onMicTest",
      Bundle().apply {
        putString("key", step.key)
        putInt("index", index)
        putInt("total", total)
        // Absent while the mic settles; -1 in the quiet before the first sentence.
        if (cue != null) putInt("cue", cue)
      },
    )
  }

  private fun stopCaptureInternal() {
    lock.withLock {
      val record = recorder ?: return
      captureGeneration++
      recorder = null
      silence.stop()
      mainHandler.removeCallbacks(micLook)
      record.removeOnRoutingChangedListener(routingListener)
      try {
        record.stop()
      } catch (e: IllegalStateException) {
        Log.w(TAG, "recorder stop failed", e)
      }
      val reader = readerThread
      readerThread = null
      releaseEffects()
      // The reader may still be inside read(); stop() makes it return. Release once it's out.
      // (It never takes the lock, so waiting here can't deadlock.)
      reader?.join(200)
      record.release()
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Playback

  private fun enqueueInternal(pcm: ByteArray, sampleRate: Int, leadFrames: Int): Double {
    if (pcm.size < 2 || sampleRate <= 0) return -1.0
    lock.withLock {
      if (track == null || trackRate != sampleRate) {
        if (track != null) releaseTrackLocked()
        if (!createTrackLocked(sampleRate)) return -1.0
      }
      val samples = ShortArray(pcm.size / 2)
      for (i in samples.indices) {
        samples[i] = ((pcm[2 * i].toInt() and 0xff) or (pcm[2 * i + 1].toInt() shl 8)).toShort()
      }
      val lead = max(0, leadFrames)
      if (lead > 0) queue.addLast(ShortArray(lead))
      val start = acceptedEnd + lead
      queue.addLast(samples)
      acceptedEnd = start + samples.size
      recordLevels(samples, start, sampleRate)
      drainedSent = false
      wake.signalAll()
      return start.toDouble()
    }
  }

  private fun recordLevels(samples: ShortArray, start: Long, sampleRate: Int) {
    val block = max(1, sampleRate * LEVEL_BLOCK_MS / 1000)
    var offset = 0
    while (offset < samples.size) {
      val end = min(samples.size, offset + block)
      var sumSquares = 0.0
      for (i in offset until end) {
        val scaled = samples[i] / 32768.0
        sumSquares += scaled * scaled
      }
      levels.addLast(LevelBlock(start + offset, start + end, sqrt(sumSquares / (end - offset))))
      offset = end
    }
  }

  /** Called with the lock held. */
  private fun createTrackLocked(sampleRate: Int): Boolean {
    try {
      beginSessionLocked()
    } catch (e: CodedException) {
      Log.w(TAG, "no audio focus for playback", e)
      return false
    }
    val created = buildTrackLocked(sampleRate)
    if (created == null) {
      endSessionIfIdle()
      return false
    }
    track = created
    trackRate = sampleRate
    acceptedEnd = 0
    writtenEnd = 0
    levels.clear()
    queue.clear()
    drainedSent = true
    if (!haltedLocked()) {
      try {
        created.play()
      } catch (e: IllegalStateException) {
        Log.w(TAG, "play failed", e)
      }
    }
    val generation = ++playbackGeneration
    writerThread = Thread({ writeLoop(created, generation) }, "jophiel-audio-playback").also { it.start() }
    return true
  }

  /** Called with the lock held. A streaming voice-call track on the recorder's session, or null. */
  private fun buildTrackLocked(sampleRate: Int): AudioTrack? {
    // At least 100 ms of room, so the writer thread can be late now and then without a gap.
    val created = buildVoiceTrack(sampleRate, recorder?.audioSessionId ?: micTestSession, 100) ?: return null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      // Start as soon as 20 ms is buffered, not when the whole buffer is full.
      try {
        created.setStartThresholdInFrames(min(sampleRate / 50, created.bufferSizeInFrames))
      } catch (e: Exception) {
        Log.w(TAG, "start threshold not set", e)
      }
    }
    return created
  }

  /** Called with the lock held. */
  private fun releaseTrackLocked() {
    playbackGeneration++
    queue.clear()
    levels.clear()
    acceptedEnd = 0
    writtenEnd = 0
    drainedSent = true
    paused = false
    val current = track ?: return
    track = null
    trackRate = 0
    try {
      current.pause()
      current.flush()
    } catch (e: IllegalStateException) {
      Log.w(TAG, "track stop failed", e)
    }
    current.release()
    writerThread = null
    wake.signalAll()
  }

  /** Called with the lock held. */
  private fun headLocked(): Long {
    val current = track ?: return 0
    return try {
      current.playbackHeadPosition.toLong() and 0xffffffffL
    } catch (e: IllegalStateException) {
      0
    }
  }

  /** Called with the lock held. */
  private fun levelLocked(): Double {
    if (track == null || haltedLocked()) return 0.0
    val head = headLocked()
    while (levels.isNotEmpty() && levels.first().end <= head) levels.removeFirst()
    val block = levels.firstOrNull() ?: return 0.0
    return if (block.start <= head) block.rms else 0.0
  }

  private fun writeLoop(target: AudioTrack, generation: Int) {
    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
    var current: ShortArray? = null
    var offset = 0
    var lastHead = -1L
    var stalledSince = 0L
    lock.withLock {
      while (playbackGeneration == generation) {
        if (current == null) {
          current = queue.pollFirst()
          offset = 0
        }
        val block = current
        if (block == null) {
          val head = headLocked()
          if (haltedLocked()) {
            // Not moving on purpose; the stall clock starts again once it goes on.
            stalledSince = SystemClock.uptimeMillis()
          } else {
            if (head >= writtenEnd) {
              if (!drainedSent) {
                drainedSent = true
                emit("onPlaybackDrained", Bundle())
              }
            } else if (head != lastHead) {
              lastHead = head
              stalledSince = SystemClock.uptimeMillis()
            } else if (SystemClock.uptimeMillis() - stalledSince > STALL_PAD_AFTER_MS) {
              // The tail is shorter than what the track waits for before it plays: push it out.
              val pad = max(1, trackRate / 50)
              queue.addLast(ShortArray(pad))
              acceptedEnd += pad
              stalledSince = SystemClock.uptimeMillis()
              continue
            }
          }
          wake.await(10, TimeUnit.MILLISECONDS)
          continue
        }
        val written = try {
          target.write(block, offset, block.size - offset, AudioTrack.WRITE_NON_BLOCKING)
        } catch (e: Exception) {
          Log.w(TAG, "track write failed", e)
          return
        }
        if (written < 0) {
          Log.w(TAG, "track write error $written")
          return
        }
        offset += written
        writtenEnd += written
        if (offset >= block.size) {
          current = null
        } else {
          // The track's buffer is full (or paused): wait for room.
          wake.await(5, TimeUnit.MILLISECONDS)
        }
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // A line over the reply

  private fun playLineInternal(pcm: ByteArray, sampleRate: Int, gapMs: Int): Int {
    if (pcm.size < 2 || sampleRate <= 0) return -1
    lock.withLock {
      try {
        beginSessionLocked()
      } catch (e: CodedException) {
        Log.w(TAG, "no audio focus for a line", e)
        return -1
      }
      stopLineLocked()
      val target = buildTrackLocked(sampleRate)
      if (target == null) {
        releaseLineHoldLocked()
        endSessionIfIdle()
        return -1
      }
      val samples = ShortArray(pcm.size / 2)
      for (i in samples.indices) {
        samples[i] = ((pcm[2 * i].toInt() and 0xff) or (pcm[2 * i + 1].toInt() shl 8)).toShort()
      }
      lineTrack = target
      lineSamples = samples
      lineRate = sampleRate
      // The reply stops before the first word of the line, not under it.
      heldForLine = true
      try {
        track?.pause()
        target.play()
      } catch (e: IllegalStateException) {
        Log.w(TAG, "line failed to start", e)
        stopLineLocked()
        releaseLineHoldLocked()
        endSessionIfIdle()
        return -1
      }
      val token = ++lineToken
      Thread({ lineLoop(target, samples, token, max(0, gapMs).toLong()) }, "jophiel-audio-line").start()
      return token
    }
  }

  private fun lineLoop(target: AudioTrack, samples: ShortArray, token: Int, gapMs: Long) {
    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
    lock.withLock {
      // Silence behind the line, a whole buffer of it: a track may not start (or play its end out)
      // on less than that.
      val padded = samples.copyOf(samples.size + target.bufferSizeInFrames)
      var offset = 0
      var lastHead = -1L
      var movedAt = SystemClock.uptimeMillis()
      while (lineTrack === target) {
        val head = linePlayedLocked()
        if (head >= samples.size) break
        if (head != lastHead) {
          lastHead = head
          movedAt = SystemClock.uptimeMillis()
        } else if (SystemClock.uptimeMillis() - movedAt > LINE_STALL_MS) {
          Log.w(TAG, "line stalled at $head of ${samples.size}")
          break
        }
        if (offset < padded.size) {
          val written = try {
            target.write(padded, offset, padded.size - offset, AudioTrack.WRITE_NON_BLOCKING)
          } catch (e: Exception) {
            Log.w(TAG, "line write failed", e)
            break
          }
          if (written < 0) {
            Log.w(TAG, "line write error $written")
            break
          }
          offset += written
        }
        wake.await(10, TimeUnit.MILLISECONDS)
      }
      if (lineTrack !== target) return // cut off or replaced: whoever did that settles it
      val played = linePlayedLocked()
      stopLineLocked()
      emit(
        "onLineEnded",
        Bundle().apply {
          putInt("token", token)
          putDouble("playedFrames", played.toDouble())
        },
      )
      // A breath before she picks her sentence up again; none when there's nothing to pick up.
      val until = SystemClock.uptimeMillis() + gapMs
      while (lineToken == token && track != null && SystemClock.uptimeMillis() < until) {
        wake.await(10, TimeUnit.MILLISECONDS)
      }
      if (lineToken != token || lineTrack != null) return // another line took over the hold
      releaseLineHoldLocked()
      endSessionIfIdle()
    }
  }

  /** Called with the lock held. Drops the line's track; the reply stays held (see releaseLineHoldLocked). */
  private fun stopLineLocked() {
    val current = lineTrack ?: return
    lineTrack = null
    try {
      current.pause()
      current.flush()
    } catch (e: IllegalStateException) {
      Log.w(TAG, "line stop failed", e)
    }
    current.release()
    wake.signalAll()
  }

  /** Called with the lock held. The reply goes on, unless the user is talking over it. */
  private fun releaseLineHoldLocked() {
    if (!heldForLine) return
    heldForLine = false
    try {
      if (!haltedLocked()) track?.play()
    } catch (e: IllegalStateException) {
      Log.w(TAG, "reply resume after a line failed", e)
    }
    wake.signalAll()
  }

  /** Called with the lock held. Frames of the line that have played, never more than it has. */
  private fun linePlayedLocked(): Long {
    val current = lineTrack ?: return 0
    val head = try {
      current.playbackHeadPosition.toLong() and 0xffffffffL
    } catch (e: IllegalStateException) {
      0L
    }
    return min(head, lineSamples.size.toLong())
  }

  /** Called with the lock held. */
  private fun lineLevelLocked(): Double {
    if (lineTrack == null) return 0.0
    val start = linePlayedLocked().toInt()
    val end = min(lineSamples.size, start + max(1, lineRate * LEVEL_BLOCK_MS / 1000))
    if (start >= end) return 0.0
    var sumSquares = 0.0
    for (i in start until end) {
      val scaled = lineSamples[i] / 32768.0
      sumSquares += scaled * scaled
    }
    return sqrt(sumSquares / (end - start))
  }
}
