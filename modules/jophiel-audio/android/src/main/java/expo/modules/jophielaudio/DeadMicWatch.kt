package expo.modules.jophielaudio

import kotlin.math.min

/** Frames are 20 ms (FRAME_SAMPLES). */
private const val FRAMES_PER_SECOND = 50

/** The longest silence a live mic gave on the S21 was about 0.5 s (2026-12-23), so 1 s means it's dead. */
private const val DEAD_AFTER = FRAMES_PER_SECOND

/** Reopened and still nothing: 3 s, 6 s, 12 s, 24 s, then every 30 s. Also the least time between two reopenings. */
private const val FIRST_RETRY = 3 * FRAMES_PER_SECOND
private const val LAST_RETRY = 30 * FRAMES_PER_SECOND

/**
 * Decides when a mic that delivers only exact zeros is closed and opened again, at any point in a call.
 * It outlives the recorder it reopens, so a mic that stays dead is tried less and less often.
 *
 * Only decides (frames in, yes or no out), so it's tested without a phone.
 */
internal class DeadMicWatch {
  private var zeros = 0

  /** Reopened this many times without any real sound since. */
  private var tries = 0
  private var sinceReopened = FIRST_RETRY

  /** A new call: nothing counted, nothing tried. */
  @Synchronized fun reset() {
    zeros = 0
    tries = 0
    sinceReopened = FIRST_RETRY
  }

  /**
   * One frame from the mic. `playing`: her voice is playing (some headsets mute their mic meanwhile, so
   * zeros prove nothing then), or null when that isn't known right now: the frame just isn't counted.
   * True: reopen the mic.
   */
  @Synchronized fun frame(allZero: Boolean, playing: Boolean?): Boolean {
    if (sinceReopened < FIRST_RETRY) sinceReopened++
    if (!allZero) {
      zeros = 0
      tries = 0
      return false
    }
    if (playing == null) return false
    if (playing) {
      zeros = 0
      return false
    }
    zeros++
    if (zeros < wait() || sinceReopened < FIRST_RETRY) return false
    zeros = 0
    sinceReopened = 0
    tries++
    return true
  }

  private fun wait(): Int = if (tries == 0) DEAD_AFTER else min(FIRST_RETRY shl min(tries - 1, 4), LAST_RETRY)
}
