package expo.modules.jophielaudio

import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import android.util.Log

private const val TAG = "JophielAudio"

/** As her voice usually is (24 kHz). */
private const val RATE = 24_000
private const val CHUNK_MS = 100
private const val BUFFER_MS = 500

/** The track broke (the audio server restarted, say): wait this long before building another. */
private const val REBUILD_AFTER_MS = 1_000L

/**
 * Silence on the voice-call output for as long as the mic is open. Seen on the S21 (2026-12-23): 3.0 s after
 * her voice ends, the mic delivers only exact zeros until something plays again, whichever mic it is. That is
 * how long Android waits before it puts an idle output to sleep; with this track it's never idle.
 *
 * A track of its own that nobody else looks at: her reply's clock, its level and the end of the session
 * don't know about it. If it can't play, the call goes on without it.
 */
internal class SilentOutput {
  @Volatile private var track: AudioTrack? = null

  val on: Boolean
    get() = track != null

  /** `session`: the recorder's, as her voice uses. Does nothing while it's already on. */
  @Synchronized fun start(session: Int) {
    if (track != null) return
    val made = buildVoiceTrack(RATE, session, BUFFER_MS)
    if (made == null) {
      Log.w(TAG, "silence: no track, the output can fall asleep")
      return
    }
    try {
      made.play()
    } catch (e: IllegalStateException) {
      Log.w(TAG, "silence: failed to start, the output can fall asleep", e)
      made.release()
      return
    }
    track = made
    Thread({ feed(made, session) }, "jophiel-audio-silence").start()
  }

  /** Quiet at once; the feeding thread releases the track. */
  @Synchronized fun stop() {
    val current = track ?: return
    track = null
    try {
      current.pause()
    } catch (e: IllegalStateException) {
      // Broken and released already.
    }
  }

  private fun feed(target: AudioTrack, session: Int) {
    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
    val zeros = ShortArray(RATE / 1000 * CHUNK_MS)
    var written = 0
    while (track === target) {
      written = try {
        target.write(zeros, 0, zeros.size, AudioTrack.WRITE_NON_BLOCKING)
      } catch (e: IllegalStateException) {
        AudioTrack.ERROR_INVALID_OPERATION
      }
      if (written < 0) break
      // The buffer is full: let some of it play.
      if (written < zeros.size) SystemClock.sleep(CHUNK_MS.toLong())
    }
    target.release()
    if (written >= 0) return
    Log.w(TAG, "silence: write error $written")
    SystemClock.sleep(REBUILD_AFTER_MS)
    synchronized(this) {
      if (track !== target) return // stopped meanwhile
      track = null
      start(session)
    }
  }
}
