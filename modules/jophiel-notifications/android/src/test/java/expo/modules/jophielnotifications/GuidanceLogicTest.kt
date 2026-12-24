package expo.modules.jophielnotifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuidanceLogicTest {
  private val left = "Turn left onto Example St"
  private val right = "Turn right"

  private fun line(id: String, step: String = left, soon: Boolean = false, metres: Int = 15, source: String = "her") =
    GuideLine(id, step, source, soon, metres, "words", "{}")

  private fun trip(vararg lines: GuideLine, id: String = "t", revision: Int = 1, repeat: Int = 0) =
    GuideTrip(id, revision, lines.toList(), repeat)

  private var clock = 0L

  private fun GuideFollow.moved(step: String?, metres: Double?, progress: Int? = null) =
    moved(step?.let { Navigation(it, metres?.let { m -> "${m.toInt()} m" }, null, progress, 900) }, clock)

  private fun GuideFollow.due() = due(clock)

  private fun at(step: String?, metres: Double?, trip: GuideTrip?, progress: Int? = null) = GuideFollow().also {
    it.load(trip)
    it.moved(step, metres, progress)
  }

  @Test
  fun eachLineAtItsDistanceOnce() {
    val follow = at(left, 200.0, trip(line("soon", soon = true, metres = 80), line("now")))
    assertNull(follow.due())
    follow.moved(left, 80.0)
    assertEquals("soon", follow.due()?.id)
    assertNull(follow.due())
    follow.moved(left, 40.0)
    assertNull(follow.due())
    follow.moved(left, 12.0)
    assertEquals("now", follow.due()?.id)
    follow.moved(left, 5.0)
    assertNull(follow.due())
  }

  @Test
  fun aDistanceThatJumpedPastStillCounts_andTheTurnOvertakesTheHeadsUp() {
    val follow = at(left, 300.0, trip(line("soon", soon = true, metres = 80), line("now")))
    follow.moved(left, 10.0)
    assertEquals("now", follow.due()?.id)
    assertNull(follow.due())
  }

  @Test
  fun aWaitingHeadsUpIsOverOnceTheTurnIsDue() {
    val follow = at(left, 60.0, trip(line("soon", soon = true, metres = 80), line("now")))
    follow.due()
    assertTrue(follow.wanted("soon"))
    follow.moved(left, 10.0)
    follow.due()
    assertFalse(follow.wanted("soon"))
    assertTrue(follow.wanted("now"))
  }

  @Test
  fun theWrongStepIsNeverSaid() {
    val follow = at(right, 10.0, trip(line("now")))
    assertNull(follow.due())
    follow.moved(null, null)
    clock += 60_000
    assertNull(follow.due())
  }

  @Test
  fun aLineForALaterStepIsReadyAsSoonAsMapsShowsIt() {
    val follow = at(left, 10.0, trip(line("a"), line("b", step = "turn  RIGHT", metres = 30)))
    assertEquals("a", follow.due()?.id)
    follow.moved(right, 25.0)
    assertEquals("b", follow.due()?.id)
    assertFalse(follow.wanted("a"))
  }

  @Test
  fun herLateLineDoesNotRepeatWhatMapsAlreadySaid() {
    val follow = at(left, 14.0, trip(line("maps", source = "maps")))
    clock += GuideFollow.HOLD_MS
    assertEquals("maps", follow.due()?.id)
    follow.load(trip(line("hers"), revision = 2))
    assertNull(follow.due())
    // The step's notification going and coming back (a reroute check) is still the same step.
    follow.moved(null, null)
    follow.moved(left, 12.0)
    assertNull(follow.due())
  }

  @Test
  fun aReplacedLineGivesItsPlaceToTheNewOne() {
    val follow = at(left, 60.0, trip(line("old", soon = true, metres = 80)))
    follow.due()
    assertFalse(follow.replaced("old"))
    follow.load(trip(line("new", soon = true, metres = 80), revision = 2))
    assertFalse(follow.wanted("old"))
    assertTrue(follow.replaced("old"))
    assertEquals("new", follow.due()?.id)
  }

  @Test
  fun anOlderAnswerIsIgnored_andStoppingEndsEverything() {
    val follow = at(left, 60.0, trip(line("new"), revision = 5))
    follow.load(trip(line("old"), revision = 4))
    assertEquals(listOf("new"), follow.waiting.map { it.id })
    follow.moved(left, 10.0)
    follow.due()
    follow.load(null)
    assertFalse(follow.wanted("new"))
    assertFalse(follow.guiding)
  }

  @Test
  fun theDistanceKeptIsWhereItStarted() {
    val follow = at(left, 78.0, trip(line("soon", soon = true, metres = 80)))
    follow.due()
    follow.moved(left, 50.0)
    assertEquals(78.0, follow.metresOf("soon")!!, 0.0)
    follow.started("soon", clock)
    assertEquals(50.0, follow.metresOf("soon")!!, 0.0)
  }

  @Test
  fun whenMapsStopsGivingTheDistance_itsOwnCountOfMetresTimesTheTurn() {
    val follow = at(left, 61.0, trip(line("now")), progress = 200)
    clock += 1_000
    follow.moved(left, 61.0, progress = 204)
    // Standing at a light: time passes, nothing is said.
    clock += 90_000
    follow.moved(left, null, progress = 215)
    assertNull(follow.due())
    follow.moved(left, null, progress = 245)
    assertNull(follow.due())
    follow.moved(left, null, progress = 246)
    assertEquals("now", follow.due()?.id)
    assertEquals(15.0, follow.metresOf("now")!!, 0.0)
  }

  @Test
  fun withoutThatCount_walkingPaceTimesIt() {
    val follow = at(left, 50.0, trip(line("now")))
    follow.moved(left, null)
    assertTrue(follow.untold)
    clock += 20_000
    assertNull(follow.due())
    clock += 5_000
    assertEquals("now", follow.due()?.id)
    assertFalse(follow.untold)
  }

  @Test
  fun aStepWithNoDistanceIsAtHand_onceItStays() {
    val follow = at("Rerouting...", null, trip(line("maps", step = "Rerouting..."), line("now")))
    assertNull(follow.due())
    clock += 1_000
    follow.moved(left, null)
    assertNull(follow.due())
    clock += GuideFollow.HELD_MS
    assertEquals("now", follow.due()?.id)
    assertNull(follow.metresOf("now"))
  }

  @Test
  fun aFlickerToAnotherStepAndBackSaysNothingTwice() {
    val follow = at(left, 10.0, trip(line("a")))
    assertEquals("a", follow.due()?.id)
    clock += 1_000
    follow.moved(right, 160.0)
    clock += 2_000
    follow.moved(left, 9.0)
    assertTrue(follow.wanted("a"))
    follow.load(trip(line("again"), revision = 2))
    assertNull(follow.due())
    // Really left, and later back on the same words: a new turn.
    follow.moved(right, 160.0)
    clock += 60_000
    follow.moved(left, 9.0)
    assertEquals("again", follow.due()?.id)
  }

  // ---- Maps' own words wait until its step has stayed ----

  /** What is given while Maps shows these steps in turn, `every` ms each, with the timer as [Guidance] runs it. */
  private fun GuideFollow.playing(steps: List<Pair<String, Double?>>, every: Long): List<String> {
    val given = mutableListOf<String>()
    fun ask() { while (true) given += (due() ?: break).id }
    for ((step, metres) in steps) {
      moved(step, metres)
      ask()
      val until = clock + every
      while (true) {
        val next = lookIn(clock) ?: break
        if (clock + next >= until) break
        clock += next
        ask()
      }
      clock = until
    }
    return given
  }

  @Test
  fun mapsGoingBackAndForth_saysNothing_untilOneStays() {
    val follow = GuideFollow()
    follow.load(trip(line("a", source = "maps"), line("b", step = right, source = "maps")))
    // A reroute: two steps, 0.5 s each for 20 s, every one "0 m" away.
    val flips = (0 until 40).map { (if (it % 2 == 0) left else right) to 0.0 }
    assertEquals(emptyList<String>(), follow.playing(flips, 500))
    // The last one stays. No new word from Maps: the timer alone gives it, once, on time.
    val stayed = clock - 500
    assertEquals(listOf("b"), follow.playing(listOf(right to 0.0), 1_600))
    assertTrue(clock - stayed <= GuideFollow.HOLD_MS + 100)
    assertEquals(emptyList<String>(), follow.playing(listOf(right to 0.0), 30_000))
  }

  @Test
  fun threeStepsInTurnSayNothingEither() {
    val follow = GuideFollow()
    val words = listOf(left, right, "Example Rd")
    follow.load(trip(*words.map { line(it, step = it, source = "maps") }.toTypedArray()))
    assertEquals(emptyList<String>(), follow.playing((0 until 40).map { words[it % 3] to 0.0 }, 500))
  }

  @Test
  fun aRealShortStepIsSaidOnceItStayed_andANormalTurnIsNotLate() {
    val short = GuideFollow()
    short.load(trip(line("maps", source = "maps")))
    assertEquals(listOf("maps"), short.playing(listOf(left to 8.0), 2_500))
    val normal = at(left, 120.0, trip(line("maps", source = "maps")))
    clock += 60_000
    normal.moved(left, 15.0)
    assertEquals("maps", normal.due()?.id)
    // Maps' notification blinking on one step isn't another step: no second wait.
    val blinked = at(left, 120.0, trip(line("maps", source = "maps")))
    clock += 60_000
    blinked.moved(null, null)
    clock += 500
    blinked.moved(left, 15.0)
    assertEquals("maps", blinked.due()?.id)
  }

  @Test
  fun herOwnLineDoesNotWait() {
    val follow = at(left, 0.0, trip(line("maps", source = "maps"), line("hers")))
    assertEquals("hers", follow.due()?.id)
    assertNull(follow.lookIn(clock))
  }

  // ---- The same words twice in a row ----

  private fun GuideFollow.after(ms: Long, step: String?, metres: Double?, progress: Int? = null): Boolean {
    clock += ms
    return moved(step, metres, progress)
  }

  @Test
  fun closeAndThenFarInTheSameWords_isTheNextTurn_saidToo() {
    val follow = at(left, 50.0, trip(line("a")))
    follow.after(20_000, left, 10.0)
    assertEquals("a", follow.due()?.id)
    assertFalse(follow.after(5_000, left, 80.0))
    assertTrue(follow.after(3_000, left, 76.0))
    assertEquals(1, follow.repeat)
    // The backend's lines are still the last turn's until it has heard.
    follow.load(trip(line("late"), revision = 2))
    follow.after(40_000, left, 10.0)
    assertNull(follow.due())
    follow.load(trip(line("b"), revision = 3, repeat = 1))
    assertEquals("b", follow.due()?.id)
    // And a third.
    follow.after(5_000, left, 90.0)
    follow.after(2_000, left, 88.0)
    assertEquals(2, follow.repeat)
    follow.after(2_000, right, 60.0)
    assertEquals(0, follow.repeat)
  }

  @Test
  fun aFlickerOfTheDistanceIsNoNewTurn() {
    val follow = at(left, 12.0, trip(line("a")))
    assertEquals("a", follow.due()?.id)
    assertFalse(follow.after(1_000, left, 160.0))
    assertFalse(follow.after(1_500, left, 11.0))
    assertFalse(follow.after(60_000, left, 9.0))
    assertEquals(0, follow.repeat)
    assertTrue(follow.wanted("a"))
  }

  @Test
  fun aRoundedDistanceWobblingIsNoNewTurn() {
    val follow = at(left, 122.0, trip(line("a")))
    listOf(137.0, 122.0, 165.0, 60.0, 75.0, 55.0, 61.0).forEach { assertFalse(follow.after(3_000, left, it)) }
    // Walking back the way they came: further by a little at a time.
    listOf(70.0, 85.0, 100.0, 120.0).forEach { assertFalse(follow.after(10_000, left, it)) }
    assertEquals(0, follow.repeat)
  }

  @Test
  fun waitingAtALightCloseToTheTurnIsNoNewTurn() {
    val follow = at(left, 50.0, trip(line("a")), progress = 100)
    follow.after(5_000, left, null, progress = 104)
    follow.after(90_000, left, 50.0, progress = 100)
    follow.after(90_000, left, 55.0, progress = 98)
    follow.after(5_000, left, 55.0, progress = 98)
    assertEquals(0, follow.repeat)
  }

  @Test
  fun mapsCountPastTheTurn_isTheNextOne_evenWithNoDistance() {
    val follow = at(left, 46.0, trip(line("a")), progress = 38)
    follow.after(20_000, left, null, progress = 70)
    assertEquals("a", follow.due()?.id)
    // At the point (84) and a little past it: Maps may only be slow to change its words.
    assertFalse(follow.after(10_000, left, null, progress = 94))
    assertFalse(follow.after(4_000, left, null, progress = 99))
    assertTrue(follow.after(3_000, left, null, progress = 103))
    assertEquals(1, follow.repeat)
    follow.load(trip(line("b"), revision = 2, repeat = 1))
    // Too short for a distance: it's at hand.
    assertEquals("b", follow.due()?.id)
  }

  @Test
  fun aGlitchOfMapsCountIsNoNewTurn() {
    val follow = at(left, 61.0, trip(line("a")), progress = 32)
    assertFalse(follow.after(1_000, left, null, progress = 285))
    assertFalse(follow.after(200, left, null, progress = 40))
    assertFalse(follow.after(5_000, left, null, progress = 50))
    assertEquals(0, follow.repeat)
  }

  @Test
  fun missedTheTurnAndReroutedToOneInTheSameWords() {
    val follow = at(left, 20.0, trip(line("a", metres = 25)))
    assertEquals("a", follow.due()?.id)
    follow.after(3_000, "Rerouting...", null)
    follow.after(2_000, left, 180.0)
    assertEquals(0, follow.repeat)
    assertTrue(follow.after(2_500, left, 178.0))
    assertEquals(1, follow.repeat)
  }
}
