package expo.modules.jophielaudio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeadMicWatchTest {
  private val watch = DeadMicWatch()

  private fun sound() = watch.frame(allZero = false, playing = false)

  /** Seconds of exact zeros until it wants the mic reopened, or null if it never does within `most`. */
  private fun reopensAfter(most: Int = 60): Double? {
    for (frame in 1..most * 50) if (watch.frame(allZero = true, playing = false)) return frame / 50.0
    return null
  }

  @Test fun oneSecondOfZerosAtAnyPoint() {
    assertEquals(1.0, reopensAfter()!!, 0.0)
  }

  @Test fun longAfterRealSoundToo() {
    repeat(5_000) { assertFalse(sound()) }
    assertEquals(1.0, reopensAfter()!!, 0.0)
  }

  @Test fun theShortSilencesOfALiveMicAreNothing() {
    repeat(100) {
      repeat(49) { assertFalse(watch.frame(allZero = true, playing = false)) }
      assertFalse(sound())
    }
  }

  @Test fun notWhileShePlays() {
    repeat(1_000) { assertFalse(watch.frame(allZero = true, playing = true)) }
    // The second starts when she's done.
    assertEquals(1.0, reopensAfter()!!, 0.0)
  }

  @Test fun notKnowingWhetherShePlaysKeepsTheCount() {
    repeat(49) { assertFalse(watch.frame(allZero = true, playing = false)) }
    repeat(100) { assertFalse(watch.frame(allZero = true, playing = null)) }
    assertTrue(watch.frame(allZero = true, playing = false))
  }

  @Test fun aMicThatStaysDeadIsTriedLessAndLessOften() {
    assertEquals(listOf(1.0, 3.0, 6.0, 12.0, 24.0, 30.0, 30.0, 30.0), List(8) { reopensAfter() })
  }

  @Test fun herTalkingDoesNotStartTheTriesOver() {
    reopensAfter()
    reopensAfter()
    watch.frame(allZero = true, playing = true)
    assertEquals(6.0, reopensAfter()!!, 0.0)
  }

  @Test fun realSoundStartsOver() {
    repeat(4) { reopensAfter() }
    repeat(200) { sound() }
    assertEquals(1.0, reopensAfter()!!, 0.0)
  }

  @Test fun neverTwiceWithinThreeSeconds() {
    reopensAfter()
    sound()
    // One frame of sound was 20 ms of the three seconds.
    assertEquals(2.98, reopensAfter()!!, 0.001)
  }

  @Test fun aNewCallStartsOver() {
    repeat(3) { reopensAfter() }
    watch.reset()
    assertEquals(1.0, reopensAfter()!!, 0.0)
  }
}
